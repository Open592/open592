package org.open592.lint;

import com.puppycrawl.tools.checkstyle.api.AbstractCheck;
import com.puppycrawl.tools.checkstyle.api.DetailAST;
import com.puppycrawl.tools.checkstyle.api.TokenTypes;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Checkstyle rule permitting only Javadoc comments on public or protected API declarations. */
public final class DocCommentsOnlyCheck extends AbstractCheck {

    private static final Pattern BYPASS_PREFIX_PATTERN = Pattern.compile("^open592-lint-ignore\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern BYPASS_DIRECTIVE_PATTERN = Pattern
            .compile("^open592-lint-ignore\\(\\s*([a-z][a-z0-9-]*)\\s*\\)\\s*:\\s*(.+)$");

    private static final Set<String> ALLOWED_BYPASS_RULES = Set.of("doc-comments-only");

    private static final int MIN_BYPASS_REASON_LENGTH = 10;

    private static final Set<Integer> API_DECLARATION_TOKENS = Set.of(TokenTypes.CLASS_DEF,
            TokenTypes.INTERFACE_DEF, TokenTypes.ENUM_DEF, TokenTypes.RECORD_DEF,
            TokenTypes.ANNOTATION_DEF, TokenTypes.METHOD_DEF, TokenTypes.CTOR_DEF,
            TokenTypes.COMPACT_CTOR_DEF, TokenTypes.VARIABLE_DEF, TokenTypes.ENUM_CONSTANT_DEF,
            TokenTypes.PACKAGE_DEF);

    private static final Set<Integer> TYPE_BODY_TOKENS = Set.of(TokenTypes.CLASS_DEF,
            TokenTypes.INTERFACE_DEF, TokenTypes.ENUM_DEF, TokenTypes.RECORD_DEF,
            TokenTypes.ANNOTATION_DEF);

    private static final Set<Integer> BODY_BLOCK_TOKENS = Set.of(TokenTypes.SLIST,
            TokenTypes.STATIC_INIT, TokenTypes.INSTANCE_INIT, TokenTypes.LAMBDA);

    private final Set<Integer> bypassedDocLines = new HashSet<>();

    /** Returns tokens required by this check. */
    @Override
    public int[] getDefaultTokens() {
        return new int[]{TokenTypes.SINGLE_LINE_COMMENT, TokenTypes.BLOCK_COMMENT_BEGIN};
    }

    /** Returns acceptable tokens for this check. */
    @Override
    public int[] getAcceptableTokens() {
        return getDefaultTokens();
    }

    /** Returns required tokens for this check. */
    @Override
    public int[] getRequiredTokens() {
        return getDefaultTokens();
    }

    /** Enables comment node inclusion in the Checkstyle AST. */
    @Override
    public boolean isCommentNodesRequired() {
        return true;
    }

    /** Collects valid reasoned bypass directives before visiting comment tokens. */
    @Override
    public void beginTree(DetailAST rootAst) {
        this.bypassedDocLines.clear();
        collectBypassedDocLines(rootAst);
    }

    private void collectBypassedDocLines(DetailAST node) {
        for (DetailAST current = node; current != null; current = current.getNextSibling()) {
            if (current.getType() == TokenTypes.SINGLE_LINE_COMMENT) {
                DetailAST contentNode = current.getFirstChild();
                String content = contentNode != null ? contentNode.getText() : "";
                if (!containsThirdPartySuppression(content)
                        && parseBypassDirective(content).isValid()) {
                    this.bypassedDocLines.add(current.getLineNo() + 1);
                }
            } else if (current.getType() == TokenTypes.BLOCK_COMMENT_BEGIN) {
                DetailAST contentNode = current.getFirstChild();
                String content = contentNode != null ? contentNode.getText() : "";
                if (!isJavadocBody(content) && !containsThirdPartySuppression(content)
                        && parseBypassDirective(content).isValid()) {
                    DetailAST endNode = current.getLastChild();
                    int endLine = endNode != null ? endNode.getLineNo() : current.getLineNo();
                    this.bypassedDocLines.add(endLine + 1);
                }
            }
            if (current.getFirstChild() != null) {
                collectBypassedDocLines(current.getFirstChild());
            }
        }
    }

    /** Inspects every comment token and reports non-Javadoc or non-public comments. */
    @Override
    public void visitToken(DetailAST ast) {
        DetailAST contentNode = ast.getFirstChild();
        String content = contentNode != null ? contentNode.getText() : "";
        if (containsThirdPartySuppression(content)) {
            log(ast, "Inline linter suppression comments are forbidden.");
            return;
        }

        if (ast.getType() == TokenTypes.SINGLE_LINE_COMMENT) {
            BypassParseResult bypass = parseBypassDirective(content);
            if (bypass.isValid()) {
                return;
            }
            if (bypass.isInvalid()) {
                log(ast, bypass.errorMessage());
                return;
            }
            log(ast, "Inline // comments are forbidden. Use Javadoc on public APIs or 'open592-lint-ignore(doc-comments-only): <reason>'.");
            return;
        }

        boolean isJavadoc = isJavadocBody(content);
        if (!isJavadoc) {
            BypassParseResult bypass = parseBypassDirective(content);
            if (bypass.isValid()) {
                return;
            }
            if (bypass.isInvalid()) {
                log(ast, bypass.errorMessage());
                return;
            }
            log(ast, "Non-documentation block comments are forbidden. Use Javadoc on public APIs or 'open592-lint-ignore(doc-comments-only): <reason>'.");
            return;
        }

        if (this.bypassedDocLines.contains(ast.getLineNo())) {
            return;
        }

        if (isInsideExecutableBody(ast)) {
            log(ast, "Comments inside executable method or initializer bodies are forbidden.");
            return;
        }

        DetailAST target = resolveTargetDeclaration(ast);
        if (target == null || !isPublicOrProtectedApi(target)) {
            log(ast, "Javadoc comments are permitted only on public or protected API declarations.");
        }
    }

    private static boolean isJavadocBody(String content) {
        return content.startsWith("*") && !content.startsWith("**");
    }

    private static boolean containsThirdPartySuppression(String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        return lower.contains("checkstyle:off") || lower.contains("nopmd");
    }

    private static String normalizeCommentBody(String rawBody) {
        StringBuilder builder = new StringBuilder();
        for (String line : rawBody.lines().toList()) {
            String trimmed = line.trim();
            if (trimmed.startsWith("*")) {
                trimmed = trimmed.substring(1).trim();
            }
            if (!trimmed.isEmpty()) {
                if (builder.length() > 0) {
                    builder.append(' ');
                }
                builder.append(trimmed);
            }
        }
        return builder.toString().replaceAll("\\s+", " ").trim();
    }

    private static BypassParseResult parseBypassDirective(String rawBody) {
        String normalized = normalizeCommentBody(rawBody);
        if (!BYPASS_PREFIX_PATTERN.matcher(normalized).find()) {
            return BypassParseResult.none();
        }
        Matcher matcher = BYPASS_DIRECTIVE_PATTERN.matcher(normalized);
        if (!matcher.matches()) {
            return BypassParseResult.invalid(
                    "Invalid lint bypass directive; use 'open592-lint-ignore(<rule>): <reason>' with a descriptive reason.");
        }
        String rule = matcher.group(1);
        String reason = matcher.group(2).trim();
        if (!ALLOWED_BYPASS_RULES.contains(rule)) {
            return BypassParseResult.invalid("Unknown Java lint bypass rule '" + rule
                    + "'; allowed rules: doc-comments-only.");
        }
        if (reason.length() < MIN_BYPASS_REASON_LENGTH) {
            return BypassParseResult.invalid(
                    "Lint bypass for '" + rule + "' requires a descriptive reason of at least "
                            + MIN_BYPASS_REASON_LENGTH + " characters.");
        }
        return BypassParseResult.valid();
    }

    private record BypassParseResult(String kind, String errorMessage) {

        private static BypassParseResult none() {
            return new BypassParseResult("none", "");
        }

        private static BypassParseResult valid() {
            return new BypassParseResult("valid", "");
        }

        private static BypassParseResult invalid(String message) {
            return new BypassParseResult("invalid", message);
        }

        private boolean isValid() {
            return "valid".equals(this.kind);
        }

        private boolean isInvalid() {
            return "invalid".equals(this.kind);
        }
    }

    private static boolean isInsideExecutableBody(DetailAST ast) {
        DetailAST current = ast.getParent();
        while (current != null) {
            if (BODY_BLOCK_TOKENS.contains(current.getType())) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    private static DetailAST resolveTargetDeclaration(DetailAST commentAst) {
        DetailAST current = commentAst.getParent();
        while (current != null && (current.getType() == TokenTypes.ANNOTATION
                || current.getType() == TokenTypes.MODIFIERS || current.getType() == TokenTypes.TYPE
                || current.getType() == TokenTypes.TYPE_PARAMETERS)) {
            current = current.getParent();
        }
        if (current != null && API_DECLARATION_TOKENS.contains(current.getType())) {
            return current;
        }
        DetailAST sibling = commentAst.getNextSibling();
        while (sibling != null && sibling.getType() == TokenTypes.ANNOTATION) {
            sibling = sibling.getNextSibling();
        }
        if (sibling != null && API_DECLARATION_TOKENS.contains(sibling.getType())) {
            return sibling;
        }
        return null;
    }

    private static boolean isPublicOrProtectedApi(DetailAST declaration) {
        int type = declaration.getType();
        if (type == TokenTypes.PACKAGE_DEF || type == TokenTypes.ENUM_CONSTANT_DEF) {
            return true;
        }

        if (type == TokenTypes.VARIABLE_DEF) {
            DetailAST objBlock = declaration.getParent();
            if (objBlock == null || objBlock.getType() != TokenTypes.OBJBLOCK) {
                return false;
            }
            DetailAST enclosingType = objBlock.getParent();
            if (enclosingType == null || !TYPE_BODY_TOKENS.contains(enclosingType.getType())) {
                return false;
            }
            if (enclosingType.getType() == TokenTypes.INTERFACE_DEF) {
                return true;
            }
        }

        DetailAST objBlock = declaration.getParent();
        if (objBlock != null && objBlock.getType() == TokenTypes.OBJBLOCK) {
            DetailAST enclosingType = objBlock.getParent();
            if (enclosingType != null && enclosingType.getType() == TokenTypes.INTERFACE_DEF) {
                DetailAST modifiers = declaration.findFirstToken(TokenTypes.MODIFIERS);
                return modifiers == null
                        || modifiers.findFirstToken(TokenTypes.LITERAL_PRIVATE) == null;
            }
        }

        DetailAST modifiers = declaration.findFirstToken(TokenTypes.MODIFIERS);
        if (modifiers == null) {
            return false;
        }
        return modifiers.findFirstToken(TokenTypes.LITERAL_PUBLIC) != null
                || modifiers.findFirstToken(TokenTypes.LITERAL_PROTECTED) != null;
    }
}
