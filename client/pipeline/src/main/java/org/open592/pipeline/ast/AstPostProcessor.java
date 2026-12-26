package org.open592.pipeline.ast;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.comments.JavadocComment;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithJavadoc;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.PrimitiveType;
import com.github.javaparser.ast.type.Type;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import org.open592.pipeline.mapping.MappingSet;

/**
 * Stage 5 JavaParser AST post-processor that parses Vineflower-emitted Java sources, strips
 * non-documentation comments, applies general behavior-preserving JDK 27 compile-readiness
 * cleanups, and injects Javadoc comments from {@link MappingSet}.
 */
public final class AstPostProcessor {

    /**
     * Summary of Stage 5 AST post-processing across a directory of emitted Java source files.
     *
     * @param filesProcessed total {@code .java} files visited
     * @param filesModified files rewritten after cleanup or Javadoc injection
     * @param commentsStripped non-Javadoc comments removed across all files
     * @param javadocsInjected Javadoc blocks injected from mappings
     * @param compileFixesApplied AST compile-fix rewrites applied
     * @param parseFailures files that failed JavaParser parsing
     */
    public record ProcessReport(int filesProcessed, int filesModified, int commentsStripped,
            int javadocsInjected, int compileFixesApplied, List<String> parseFailures) {

        /**
         * Defensively copies {@code parseFailures}.
         *
         * @param filesProcessed processed file count
         * @param filesModified modified file count
         * @param commentsStripped stripped comment count
         * @param javadocsInjected injected Javadoc count
         * @param compileFixesApplied compile-fix rewrite count
         * @param parseFailures failed file paths
         */
        public ProcessReport {
            parseFailures = List.copyOf(Objects.requireNonNull(parseFailures, "parseFailures"));
        }
    }

    private final JavaParser parser;

    /** Creates a new Stage 5 AST post-processor configured for modern Java syntax. */
    public AstPostProcessor() {
        ParserConfiguration config = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setAttributeComments(true);
        this.parser = new JavaParser(config);
    }

    /**
     * Post-processes every {@code .java} source file under {@code sourcesDir} in deterministic
     * sorted order.
     *
     * @param sourcesDir directory containing Vineflower-emitted {@code .java} sources
     * @param mappings optional {@link MappingSet} supplying Javadoc comments and provenance (may be
     *            {@code null})
     * @return structured post-processing summary
     * @throws IOException if reading or writing source files fails
     */
    public ProcessReport processDirectory(Path sourcesDir, MappingSet mappings) throws IOException {
        Objects.requireNonNull(sourcesDir, "sourcesDir");
        Path normalized = sourcesDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalized)) {
            return new ProcessReport(0, 0, 0, 0, 0, List.of());
        }

        List<Path> javaFiles = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(normalized)) {
            walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".java"))
                    .forEach(javaFiles::add);
        }
        Collections.sort(javaFiles);

        Map<String, String> classRenameMap = indexClassRenames(mappings);
        Map<String, MappingSet.ClassMapping> classDocsByMapped = indexClassMappings(mappings);
        Map<String, List<MappingSet.FieldMapping>> fieldDocsByMappedOwner = indexFieldMappings(
                mappings);
        Map<String, List<MappingSet.MethodMapping>> methodDocsByMappedOwner = indexMethodMappings(
                mappings);

        int filesModified = 0;
        int commentsStripped = 0;
        int javadocsInjected = 0;
        int compileFixes = 0;
        List<String> parseFailures = new ArrayList<>();

        for (Path javaFile : javaFiles) {
            String original = Files.readString(javaFile, StandardCharsets.UTF_8);
            ParseResult<CompilationUnit> parsed = this.parser.parse(original);
            if (parsed.getResult().isEmpty()) {
                parseFailures.add(normalized.relativize(javaFile).toString().replace('\\', '/'));
                continue;
            }

            CompilationUnit unit = parsed.getResult().get();
            int strippedInFile = stripNonDocComments(unit);
            int fixesInFile = applyCompileFixes(unit);
            int docsInFile = injectJavadocs(unit, classRenameMap, classDocsByMapped,
                    fieldDocsByMappedOwner, methodDocsByMappedOwner);

            commentsStripped += strippedInFile;
            compileFixes += fixesInFile;
            javadocsInjected += docsInFile;

            String emitted = normalizeLineEndings(unit.toString());
            if (!emitted.equals(normalizeLineEndings(original))) {
                Files.writeString(javaFile, emitted, StandardCharsets.UTF_8);
                filesModified++;
            }
        }

        return new ProcessReport(javaFiles.size(), filesModified, commentsStripped,
                javadocsInjected, compileFixes, parseFailures);
    }

    /**
     * Post-processes a single Java source string in memory, returning the transformed source.
     *
     * @param source Java source text
     * @param mappings optional mapping set for Javadoc injection
     * @return post-processed Java source text with Unix LF line endings
     */
    public String processSource(String source, MappingSet mappings) {
        Objects.requireNonNull(source, "source");
        ParseResult<CompilationUnit> parsed = this.parser.parse(source);
        if (parsed.getResult().isEmpty()) {
            return normalizeLineEndings(source);
        }
        CompilationUnit unit = parsed.getResult().get();
        stripNonDocComments(unit);
        applyCompileFixes(unit);
        injectJavadocs(unit, indexClassRenames(mappings), indexClassMappings(mappings),
                indexFieldMappings(mappings), indexMethodMappings(mappings));
        return normalizeLineEndings(unit.toString());
    }

    private static int stripNonDocComments(CompilationUnit unit) {
        int removed = 0;
        List<Comment> allComments = new ArrayList<>(unit.getAllContainedComments());
        unit.getComment().ifPresent(allComments::add);
        for (Comment comment : allComments) {
            if (!(comment instanceof JavadocComment)) {
                comment.remove();
                removed++;
            }
        }
        return removed;
    }

    private static int applyCompileFixes(CompilationUnit unit) {
        int fixes = 0;
        for (CallableDeclaration<?> callable : unit.findAll(CallableDeclaration.class)) {
            fixes += widenCompoundMutatedNarrowLocals(callable, findEnclosingType(callable));
        }
        for (InitializerDeclaration initializer : unit.findAll(InitializerDeclaration.class)) {
            fixes += widenCompoundMutatedNarrowLocals(initializer, findEnclosingType(initializer));
        }
        fixes += ControlFlowNormalizer.normalize(unit);
        fixes += formatHexBitmasksAndColorLiterals(unit);
        return fixes;
    }

    private static int formatHexBitmasksAndColorLiterals(CompilationUnit unit) {
        int changes = 0;

        for (UnaryExpr unary : new ArrayList<>(unit.findAll(UnaryExpr.class))) {
            if (unary.getOperator() != UnaryExpr.Operator.MINUS
                    || !(unary.getExpression() instanceof IntegerLiteralExpr lit)) {
                continue;
            }
            String raw = lit.getValue();
            if (raw.startsWith("0x") || raw.startsWith("0X")) {
                continue;
            }
            long parsed;
            try {
                parsed = Long.parseLong(raw);
            } catch (NumberFormatException ignored) {
                continue;
            }
            long signed = -parsed;
            if (signed < Integer.MIN_VALUE || signed > Integer.MAX_VALUE) {
                continue;
            }
            int value = (int) signed;
            boolean inBitwise = isDirectBitwiseOperand(unary);
            if ((inBitwise && value <= -16) || (!inBitwise && isHexNegativeColorOrMagic(value))) {
                unary.replace(new IntegerLiteralExpr(formatIntHex(value)));
                changes++;
            }
        }

        for (IntegerLiteralExpr lit : new ArrayList<>(unit.findAll(IntegerLiteralExpr.class))) {
            String raw = lit.getValue();
            if (raw.startsWith("0x") || raw.startsWith("0X")) {
                continue;
            }
            if (lit.getParentNode().isPresent()
                    && lit.getParentNode().get() instanceof UnaryExpr parentUnary
                    && parentUnary.getOperator() == UnaryExpr.Operator.MINUS) {
                continue;
            }
            if (!isDirectBitwiseOperand(lit)) {
                continue;
            }
            int value;
            try {
                value = Integer.parseInt(raw);
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (isHexPositiveBitmask(value)) {
                lit.setValue(formatIntHex(value));
                changes++;
            }
        }

        for (LongLiteralExpr lit : new ArrayList<>(unit.findAll(LongLiteralExpr.class))) {
            String raw = lit.getValue();
            if (raw.startsWith("0x") || raw.startsWith("0X")) {
                continue;
            }
            if (!isDirectBitwiseOperand(lit)) {
                continue;
            }
            String digits = (raw.endsWith("L") || raw.endsWith("l"))
                    ? raw.substring(0, raw.length() - 1)
                    : raw;
            long value;
            try {
                value = Long.parseLong(digits);
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (value >= 0xFFL && (Long.bitCount(value + 1L) == 1 || Long.bitCount(value) == 1)) {
                lit.setValue(
                        "0x" + Long.toHexString(value).toUpperCase(java.util.Locale.ROOT) + "L");
                changes++;
            }
        }

        return changes;
    }

    private static boolean isDirectBitwiseOperand(Node node) {
        Node cursor = node;
        while (cursor.getParentNode().isPresent()) {
            Node parent = cursor.getParentNode().get();
            if (parent instanceof EnclosedExpr) {
                cursor = parent;
                continue;
            }
            if (parent instanceof BinaryExpr binary) {
                BinaryExpr.Operator op = binary.getOperator();
                return op == BinaryExpr.Operator.BINARY_AND || op == BinaryExpr.Operator.BINARY_OR
                        || op == BinaryExpr.Operator.XOR;
            }
            if (parent instanceof AssignExpr assign) {
                AssignExpr.Operator op = assign.getOperator();
                return (op == AssignExpr.Operator.BINARY_AND || op == AssignExpr.Operator.BINARY_OR
                        || op == AssignExpr.Operator.XOR)
                        && sameInstance(assign.getValue(), cursor);
            }
            return false;
        }
        return false;
    }

    private static boolean isHexPositiveBitmask(int value) {
        if (value < 0xFF) {
            return false;
        }
        if (value == Integer.MAX_VALUE) {
            return true;
        }
        if (Integer.bitCount(value + 1) == 1) {
            return true;
        }
        if (value >= 0x10000 && Integer.bitCount(value) == 1) {
            return true;
        }
        return switch (value) {
            case 0x00FF00FF, 0x00FF0000, 0x0000FF00, 0x00FFFF00, 0x00FEFEFF, 0x01000100 -> true;
            default -> false;
        };
    }

    private static boolean isHexNegativeColorOrMagic(int value) {
        if (value == 0x9E3779B9 || value == 0xC6EF3720 || value == 0xEDB88320 || value == 0xABCDABCD
                || value == 0x99DD00AA || value == 0x88FF0000) {
            return true;
        }
        if (value <= -65536 && value >= -16777216) {
            int rem = Math.abs(value % 1000);
            if (rem == 0 || rem == 1 || rem == 999) {
                return false;
            }
            return true;
        }
        if (value < -16777216 && value != Integer.MIN_VALUE && (value & 0x00FFFFFF) == 0) {
            return true;
        }
        return false;
    }

    private static String formatIntHex(int value) {
        if (value < 0) {
            return String.format(java.util.Locale.ROOT, "0x%08X", value);
        }
        return "0x" + Integer.toHexString(value).toUpperCase(java.util.Locale.ROOT);
    }

    private static TypeDeclaration<?> findEnclosingType(Node node) {
        Node cursor = node.getParentNode().orElse(null);
        while (cursor != null) {
            if (cursor instanceof TypeDeclaration<?> typeDecl) {
                return typeDecl;
            }
            cursor = cursor.getParentNode().orElse(null);
        }
        return null;
    }

    private static int widenCompoundMutatedNarrowLocals(Node scopeRoot,
            TypeDeclaration<?> enclosingType) {
        int fixes = 0;
        for (VariableDeclarationExpr decl : scopeRoot.findAll(VariableDeclarationExpr.class)) {
            if (decl.getVariables().size() != 1) {
                continue;
            }
            Type elementType = decl.getElementType();
            if (!(elementType instanceof PrimitiveType primitive)) {
                continue;
            }
            if (primitive.getType() != PrimitiveType.Primitive.BYTE
                    && primitive.getType() != PrimitiveType.Primitive.SHORT) {
                continue;
            }
            VariableDeclarator variable = decl.getVariable(0);
            if (hasExplicitNarrowCastInitializer(variable)) {
                continue;
            }
            Node lexicalScope = findLexicalScope(decl, scopeRoot);
            String varName = variable.getNameAsString();
            if (isAssignedToNarrowSink(lexicalScope, scopeRoot, enclosingType, varName, decl)) {
                continue;
            }
            if (hasCompoundOrIncrementMutation(lexicalScope, varName, decl)) {
                decl.setAllTypes(PrimitiveType.intType());
                fixes++;
            } else if (hasIntegerLiteralInitializer(variable)) {
                int unwrapped = unwrapFabricatedNarrowCasts(lexicalScope, varName,
                        primitive.getType(), decl);
                if (unwrapped > 0) {
                    decl.setAllTypes(PrimitiveType.intType());
                    fixes += unwrapped + 1;
                }
            }
        }
        return fixes;
    }

    private static boolean hasIntegerLiteralInitializer(VariableDeclarator variable) {
        if (variable.getInitializer().isEmpty()) {
            return false;
        }
        Expression init = variable.getInitializer().get();
        if (init instanceof IntegerLiteralExpr) {
            return true;
        }
        return init instanceof UnaryExpr unary
                && (unary.getOperator() == UnaryExpr.Operator.MINUS
                        || unary.getOperator() == UnaryExpr.Operator.PLUS)
                && unary.getExpression() instanceof IntegerLiteralExpr;
    }

    private static int unwrapFabricatedNarrowCasts(Node scope, String name,
            PrimitiveType.Primitive targetPrimitive, VariableDeclarationExpr originDecl) {
        int unwrapped = 0;
        for (AssignExpr assign : scope.findAll(AssignExpr.class)) {
            if (assign.getOperator() != AssignExpr.Operator.ASSIGN) {
                continue;
            }
            if (!(assign.getTarget() instanceof NameExpr target)
                    || !name.equals(target.getNameAsString())) {
                continue;
            }
            if (isShadowedBefore(assign, scope, name, originDecl)) {
                continue;
            }
            if (assign.getValue() instanceof CastExpr cast
                    && cast.getType() instanceof PrimitiveType castType
                    && castType.getType() == targetPrimitive) {
                Expression inner = cast.getExpression();
                if (inner instanceof EnclosedExpr enclosed) {
                    inner = enclosed.getInner();
                }
                assign.setValue(inner.clone());
                unwrapped++;
            }
        }
        return unwrapped;
    }

    private static boolean hasExplicitNarrowCastInitializer(VariableDeclarator variable) {
        if (variable.getInitializer().isEmpty()) {
            return false;
        }
        Expression init = variable.getInitializer().get();
        if (init instanceof CastExpr cast && cast.getType() instanceof PrimitiveType primitive) {
            return primitive.getType() == PrimitiveType.Primitive.BYTE
                    || primitive.getType() == PrimitiveType.Primitive.SHORT;
        }
        return false;
    }

    private static Node findLexicalScope(VariableDeclarationExpr decl, Node fallbackRoot) {
        Node cursor = decl.getParentNode().orElse(null);
        while (cursor != null && !sameInstance(cursor, fallbackRoot)) {
            if (cursor instanceof ForStmt || cursor instanceof BlockStmt) {
                return cursor;
            }
            cursor = cursor.getParentNode().orElse(null);
        }
        return fallbackRoot;
    }

    private static boolean hasCompoundOrIncrementMutation(Node scope, String name,
            VariableDeclarationExpr originDecl) {
        for (AssignExpr assign : scope.findAll(AssignExpr.class)) {
            if (assign.getOperator() != AssignExpr.Operator.ASSIGN
                    && assign.getTarget() instanceof NameExpr target
                    && name.equals(target.getNameAsString())
                    && !isShadowedBefore(assign, scope, name, originDecl)) {
                return true;
            }
        }
        for (UnaryExpr unary : scope.findAll(UnaryExpr.class)) {
            UnaryExpr.Operator op = unary.getOperator();
            boolean isIncDec = op == UnaryExpr.Operator.PREFIX_INCREMENT
                    || op == UnaryExpr.Operator.POSTFIX_INCREMENT
                    || op == UnaryExpr.Operator.PREFIX_DECREMENT
                    || op == UnaryExpr.Operator.POSTFIX_DECREMENT;
            if (isIncDec && unary.getExpression() instanceof NameExpr target
                    && name.equals(target.getNameAsString())
                    && !isShadowedBefore(unary, scope, name, originDecl)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAssignedToNarrowSink(Node scope, Node scopeRoot,
            TypeDeclaration<?> enclosingType, String name, VariableDeclarationExpr originDecl) {
        for (AssignExpr assign : scope.findAll(AssignExpr.class)) {
            if (assign.getOperator() != AssignExpr.Operator.ASSIGN) {
                continue;
            }
            if (!referencesDirectly(assign.getValue(), name)
                    || isShadowedBefore(assign, scope, name, originDecl)) {
                continue;
            }
            Expression target = assign.getTarget();
            if (target instanceof NameExpr targetName
                    && name.equals(targetName.getNameAsString())) {
                continue;
            }
            if (!isKnownWideAssignmentTarget(target, scopeRoot, enclosingType)) {
                return true;
            }
        }
        for (ReturnStmt ret : scope.findAll(ReturnStmt.class)) {
            if (ret.getExpression().isPresent()
                    && referencesDirectly(ret.getExpression().get(), name)
                    && !isShadowedBefore(ret, scope, name, originDecl)) {
                if (!(scopeRoot instanceof MethodDeclaration method
                        && isWidePrimitiveType(method.getType()))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isKnownWideAssignmentTarget(Expression target, Node scopeRoot,
            TypeDeclaration<?> enclosingType) {
        if (target instanceof ArrayAccessExpr) {
            Expression root = target;
            while (root instanceof ArrayAccessExpr arrayAccess) {
                root = arrayAccess.getName();
            }
            if (root instanceof NameExpr rootName) {
                return isAllDeclaredTypesWide(rootName.getNameAsString(), scopeRoot, enclosingType,
                        true);
            }
            if (root instanceof FieldAccessExpr fieldAccess
                    && isEnclosingTypeScope(fieldAccess.getScope(), enclosingType)) {
                return isAllDeclaredFieldsWide(fieldAccess.getNameAsString(), enclosingType, true);
            }
            return false;
        }
        if (target instanceof NameExpr targetName) {
            return isAllDeclaredTypesWide(targetName.getNameAsString(), scopeRoot, enclosingType,
                    false);
        }
        if (target instanceof FieldAccessExpr fieldAccess
                && isEnclosingTypeScope(fieldAccess.getScope(), enclosingType)) {
            return isAllDeclaredFieldsWide(fieldAccess.getNameAsString(), enclosingType, false);
        }
        return false;
    }

    private static boolean isAllDeclaredTypesWide(String identifier, Node scopeRoot,
            TypeDeclaration<?> enclosingType, boolean arrayElement) {
        boolean foundLocal = false;
        if (scopeRoot instanceof CallableDeclaration<?> callable) {
            for (Parameter param : callable.getParameters()) {
                if (identifier.equals(param.getNameAsString())) {
                    foundLocal = true;
                    if (!matchesWideType(param.getType(), arrayElement)) {
                        return false;
                    }
                }
            }
        }
        for (VariableDeclarationExpr decl : scopeRoot.findAll(VariableDeclarationExpr.class)) {
            for (VariableDeclarator declarator : decl.getVariables()) {
                if (identifier.equals(declarator.getNameAsString())) {
                    foundLocal = true;
                    if (!matchesWideType(declarator.getType(), arrayElement)) {
                        return false;
                    }
                }
            }
        }
        if (foundLocal) {
            return true;
        }
        return isAllDeclaredFieldsWide(identifier, enclosingType, arrayElement);
    }

    private static boolean isAllDeclaredFieldsWide(String identifier,
            TypeDeclaration<?> enclosingType, boolean arrayElement) {
        if (enclosingType == null) {
            return false;
        }
        boolean found = false;
        for (FieldDeclaration field : enclosingType.getFields()) {
            for (VariableDeclarator declarator : field.getVariables()) {
                if (identifier.equals(declarator.getNameAsString())) {
                    found = true;
                    if (!matchesWideType(declarator.getType(), arrayElement)) {
                        return false;
                    }
                }
            }
        }
        return found;
    }

    private static boolean matchesWideType(Type type, boolean arrayElement) {
        if (arrayElement) {
            return type.isArrayType() && isWidePrimitiveType(type.getElementType());
        }
        return isWidePrimitiveType(type);
    }

    private static boolean isWidePrimitiveType(Type type) {
        if (!(type instanceof PrimitiveType primitive)) {
            return false;
        }
        return switch (primitive.getType()) {
            case INT, LONG, FLOAT, DOUBLE -> true;
            default -> false;
        };
    }

    private static boolean isEnclosingTypeScope(Expression scopeExpr,
            TypeDeclaration<?> enclosingType) {
        if (enclosingType == null) {
            return false;
        }
        return scopeExpr instanceof ThisExpr || (scopeExpr instanceof NameExpr nameExpr
                && enclosingType.getNameAsString().equals(nameExpr.getNameAsString()));
    }

    private static boolean referencesDirectly(Expression expr, String name) {
        if (expr instanceof NameExpr nameExpr) {
            return name.equals(nameExpr.getNameAsString());
        }
        if (expr instanceof UnaryExpr unary && unary.getExpression() instanceof NameExpr nameExpr) {
            return name.equals(nameExpr.getNameAsString());
        }
        return false;
    }

    private static boolean isShadowedBefore(Node usage, Node outerScope, String name,
            VariableDeclarationExpr originDecl) {
        Node cursor = usage.getParentNode().orElse(null);
        while (cursor != null && !sameInstance(cursor, outerScope)) {
            if (cursor instanceof BlockStmt || cursor instanceof ForStmt) {
                for (VariableDeclarationExpr innerDecl : cursor
                        .findAll(VariableDeclarationExpr.class)) {
                    if (sameInstance(innerDecl, originDecl)) {
                        continue;
                    }
                    if (sameInstance(findLexicalScope(innerDecl, outerScope), cursor)) {
                        for (VariableDeclarator declarator : innerDecl.getVariables()) {
                            if (name.equals(declarator.getNameAsString())) {
                                return true;
                            }
                        }
                    }
                }
            }
            cursor = cursor.getParentNode().orElse(null);
        }
        return false;
    }

    private static boolean sameInstance(Node left, Node right) {
        if (left == null || right == null) {
            return left == null && right == null;
        }
        IdentityHashMap<Node, Boolean> identity = new IdentityHashMap<>(2);
        identity.put(left, Boolean.TRUE);
        return identity.containsKey(right);
    }

    private static int injectJavadocs(CompilationUnit unit, Map<String, String> classRenameMap,
            Map<String, MappingSet.ClassMapping> classDocs,
            Map<String, List<MappingSet.FieldMapping>> fieldDocs,
            Map<String, List<MappingSet.MethodMapping>> methodDocs) {
        if (classDocs.isEmpty() && fieldDocs.isEmpty() && methodDocs.isEmpty()) {
            return 0;
        }

        int injected = 0;
        String packagePrefix = unit.getPackageDeclaration()
                .map(pkg -> pkg.getNameAsString().replace('.', '/') + "/").orElse("");

        for (TypeDeclaration<?> type : unit.getTypes()) {
            String mappedInternal = packagePrefix + type.getNameAsString();
            MappingSet.ClassMapping classMapping = classDocs.get(mappedInternal);
            if (classMapping != null
                    && hasDocumentation(classMapping.doc(), classMapping.provenance())) {
                setJavadoc(type, formatJavadoc(classMapping.doc(), classMapping.provenance()));
                injected++;
            }

            List<MappingSet.FieldMapping> ownerFields = fieldDocs.getOrDefault(mappedInternal,
                    List.of());
            if (!ownerFields.isEmpty()) {
                for (FieldDeclaration fieldDecl : type.getFields()) {
                    for (VariableDeclarator variable : fieldDecl.getVariables()) {
                        for (MappingSet.FieldMapping fm : ownerFields) {
                            if (fm.mappedName().equals(variable.getNameAsString())
                                    && hasDocumentation(fm.doc(), fm.provenance())) {
                                setJavadoc(fieldDecl, formatJavadoc(fm.doc(), fm.provenance()));
                                injected++;
                                break;
                            }
                        }
                    }
                }
            }

            List<MappingSet.MethodMapping> ownerMethods = methodDocs.getOrDefault(mappedInternal,
                    List.of());
            if (!ownerMethods.isEmpty()) {
                for (ConstructorDeclaration ctorDecl : type.getConstructors()) {
                    MappingSet.MethodMapping matched = matchCallableMapping(ctorDecl, "<init>",
                            ownerMethods, classRenameMap);
                    if (matched != null && hasDocumentation(matched.doc(), matched.provenance())) {
                        setJavadoc(ctorDecl, formatJavadoc(matched.doc(), matched.provenance()));
                        injected++;
                    }
                }
                for (MethodDeclaration methodDecl : type.getMethods()) {
                    MappingSet.MethodMapping matched = matchCallableMapping(methodDecl,
                            methodDecl.getNameAsString(), ownerMethods, classRenameMap);
                    if (matched != null && hasDocumentation(matched.doc(), matched.provenance())) {
                        setJavadoc(methodDecl, formatJavadoc(matched.doc(), matched.provenance()));
                        injected++;
                    }
                }
            }
        }
        return injected;
    }

    private static MappingSet.MethodMapping matchCallableMapping(CallableDeclaration<?> decl,
            String targetName, List<MappingSet.MethodMapping> candidates,
            Map<String, String> classRenameMap) {
        List<String> actualTypes = new ArrayList<>(decl.getParameters().size());
        for (Parameter param : decl.getParameters()) {
            actualTypes.add(normalizeAstType(param.getType()));
        }

        MappingSet.MethodMapping best = null;
        int bestScore = Integer.MAX_VALUE;
        boolean ambiguous = false;

        for (MappingSet.MethodMapping mm : candidates) {
            if (!targetName.equals(mm.mappedName())
                    || !hasDocumentation(mm.doc(), mm.provenance())) {
                continue;
            }
            List<String> expectedTypes = expectedSimpleTypes(mm, classRenameMap);
            int score = matchParameterTypeScore(actualTypes, expectedTypes);
            if (score < 0) {
                continue;
            }
            if (score < bestScore) {
                bestScore = score;
                best = mm;
                ambiguous = false;
            } else if (score == bestScore) {
                ambiguous = true;
            }
        }
        return ambiguous ? null : best;
    }

    private static List<String> expectedSimpleTypes(MappingSet.MethodMapping mm,
            Map<String, String> classRenameMap) {
        org.objectweb.asm.Type[] origArgs = org.objectweb.asm.Type
                .getArgumentTypes(mm.originalDescriptor());
        List<String> result = new ArrayList<>(origArgs.length);
        if (mm.hasParameterOrder() && mm.parameterOrder().size() == origArgs.length) {
            for (int idx : mm.parameterOrder()) {
                result.add(asmTypeToSimpleName(origArgs[idx], classRenameMap));
            }
        } else {
            for (org.objectweb.asm.Type arg : origArgs) {
                result.add(asmTypeToSimpleName(arg, classRenameMap));
            }
        }
        return result;
    }

    private static int matchParameterTypeScore(List<String> actual, List<String> expected) {
        if (actual.equals(expected)) {
            return 0;
        }
        if (actual.size() >= expected.size()) {
            return -1;
        }
        int actualIdx = 0;
        int skippedDummy = 0;
        for (String expectedType : expected) {
            if (actualIdx < actual.size() && actual.get(actualIdx).equals(expectedType)) {
                actualIdx++;
            } else if (isDummyCandidatePrimitive(expectedType)) {
                skippedDummy++;
            } else {
                return -1;
            }
        }
        return actualIdx == actual.size() ? skippedDummy : -1;
    }

    private static boolean isDummyCandidatePrimitive(String simpleType) {
        return "byte".equals(simpleType) || "short".equals(simpleType) || "int".equals(simpleType)
                || "boolean".equals(simpleType);
    }

    private static String asmTypeToSimpleName(org.objectweb.asm.Type type,
            Map<String, String> classRenameMap) {
        int dims = 0;
        org.objectweb.asm.Type elem = type;
        while (elem.getSort() == org.objectweb.asm.Type.ARRAY) {
            dims++;
            elem = elem.getElementType();
        }
        String base = switch (elem.getSort()) {
            case org.objectweb.asm.Type.BOOLEAN -> "boolean";
            case org.objectweb.asm.Type.BYTE -> "byte";
            case org.objectweb.asm.Type.CHAR -> "char";
            case org.objectweb.asm.Type.SHORT -> "short";
            case org.objectweb.asm.Type.INT -> "int";
            case org.objectweb.asm.Type.LONG -> "long";
            case org.objectweb.asm.Type.FLOAT -> "float";
            case org.objectweb.asm.Type.DOUBLE -> "double";
            case org.objectweb.asm.Type.OBJECT -> {
                String internal = elem.getInternalName();
                String mapped = classRenameMap.getOrDefault(internal, internal);
                int slash = mapped.lastIndexOf('/');
                yield slash >= 0 ? mapped.substring(slash + 1) : mapped;
            }
            default -> elem.getClassName();
        };
        if (dims == 0) {
            return base;
        }
        StringBuilder sb = new StringBuilder(base);
        for (int i = 0; i < dims; i++) {
            sb.append("[]");
        }
        return sb.toString();
    }

    private static String normalizeAstType(Type type) {
        int dims = 0;
        Type cursor = type;
        while (cursor.isArrayType()) {
            dims++;
            cursor = cursor.getElementType();
        }
        String raw = cursor.asString();
        int generics = raw.indexOf('<');
        if (generics >= 0) {
            raw = raw.substring(0, generics);
        }
        int dot = raw.lastIndexOf('.');
        String base = dot >= 0 ? raw.substring(dot + 1) : raw;
        if (dims == 0) {
            return base;
        }
        StringBuilder sb = new StringBuilder(base);
        for (int i = 0; i < dims; i++) {
            sb.append("[]");
        }
        return sb.toString();
    }

    private static Map<String, String> indexClassRenames(MappingSet mappings) {
        if (mappings == null || mappings.classes().isEmpty()) {
            return Map.of();
        }
        Map<String, String> renames = new HashMap<>();
        for (MappingSet.ClassMapping cm : mappings.classes().values()) {
            renames.put(cm.originalName(), cm.mappedName());
        }
        return Collections.unmodifiableMap(renames);
    }

    private static Map<String, MappingSet.ClassMapping> indexClassMappings(MappingSet mappings) {
        if (mappings == null || mappings.classes().isEmpty()) {
            return Map.of();
        }
        Map<String, MappingSet.ClassMapping> byMapped = new HashMap<>();
        for (MappingSet.ClassMapping cm : mappings.classes().values()) {
            byMapped.put(cm.mappedName(), cm);
        }
        return Collections.unmodifiableMap(byMapped);
    }

    private static Map<String, List<MappingSet.FieldMapping>> indexFieldMappings(
            MappingSet mappings) {
        if (mappings == null || mappings.fields().isEmpty()) {
            return Map.of();
        }
        Map<String, List<MappingSet.FieldMapping>> byMappedOwner = new HashMap<>();
        for (MappingSet.FieldMapping fm : mappings.fields().values()) {
            String mappedOwner = fm.effectiveMappedOwner(mappings);
            byMappedOwner.computeIfAbsent(mappedOwner, ignored -> new ArrayList<>()).add(fm);
        }
        return Collections.unmodifiableMap(byMappedOwner);
    }

    private static Map<String, List<MappingSet.MethodMapping>> indexMethodMappings(
            MappingSet mappings) {
        if (mappings == null || mappings.methods().isEmpty()) {
            return Map.of();
        }
        Map<String, List<MappingSet.MethodMapping>> byMappedOwner = new HashMap<>();
        for (MappingSet.MethodMapping mm : mappings.methods().values()) {
            String mappedOwner = mm.effectiveMappedOwner(mappings);
            byMappedOwner.computeIfAbsent(mappedOwner, ignored -> new ArrayList<>()).add(mm);
        }
        return Collections.unmodifiableMap(byMappedOwner);
    }

    private static boolean hasDocumentation(String doc, String provenance) {
        return (doc != null && !doc.isBlank()) || (provenance != null && !provenance.isBlank());
    }

    private static String formatJavadoc(String doc, String provenance) {
        StringBuilder builder = new StringBuilder();
        if (doc != null && !doc.isBlank()) {
            builder.append(doc.trim());
        }
        if (provenance != null && !provenance.isBlank()) {
            if (!builder.isEmpty()) {
                builder.append("\n\n");
            }
            builder.append("Provenance: {@code ").append(provenance.trim()).append("}.");
        }
        return builder.toString();
    }

    private static void setJavadoc(NodeWithJavadoc<?> declaration, String content) {
        declaration.setJavadocComment(content);
    }

    private static String normalizeLineEndings(String text) {
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        return normalized.endsWith("\n") ? normalized : normalized + "\n";
    }
}
