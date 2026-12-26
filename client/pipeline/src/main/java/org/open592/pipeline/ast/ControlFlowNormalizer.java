package org.open592.pipeline.ast;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.LabeledStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import com.github.javaparser.ast.type.PrimitiveType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.VoidType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

final class ControlFlowNormalizer {

    private static final int MAX_FIXPOINT_PASSES = 64;

    private static final int MIN_SWITCH_CASES = 3;

    private ControlFlowNormalizer() {
    }

    static int normalize(CompilationUnit unit) {
        int total = 0;
        for (CallableDeclaration<?> callable : unit.findAll(CallableDeclaration.class)) {
            if (callable instanceof MethodDeclaration method && method.getBody().isPresent()) {
                total += normalizeRoot(method, method.getBody().get());
            } else if (callable instanceof ConstructorDeclaration ctor) {
                total += normalizeRoot(ctor, ctor.getBody());
            }
        }
        for (InitializerDeclaration init : unit.findAll(InitializerDeclaration.class)) {
            total += normalizeRoot(init, init.getBody());
        }
        return total;
    }

    private static int normalizeRoot(Node scopeRoot, BlockStmt body) {
        int total = 0;
        for (int pass = 0; pass < MAX_FIXPOINT_PASSES; pass++) {
            int changes = 0;
            changes += normalizeIfElseBlocks(body);
            changes += unwrapRedundantElseBlocks(body);
            changes += unwrapInvertedEarlyReturnGuards(scopeRoot, body);
            changes += dropRedundantVoidTailReturns(scopeRoot, body);
            changes += foldSequentialEqualityReturns(scopeRoot, body);
            changes += normalizeInvertedTernaries(body);
            changes += normalizeReversedForLoopBounds(body);
            changes += removeDeadPureBooleanBranches(scopeRoot, body);
            changes += simplifyConstantReturnTernaries(scopeRoot, body);
            total += changes;
            if (changes == 0) {
                break;
            }
        }
        int switchChanges = recoverSwitches(scopeRoot, body);
        total += switchChanges;
        if (switchChanges > 0) {
            total += inlineSyntheticSwitchCopies(scopeRoot, body);
        }
        return total;
    }

    private static int normalizeInvertedTernaries(BlockStmt root) {
        int changes = 0;
        List<ConditionalExpr> ternaries = root.findAll(ConditionalExpr.class);
        for (int i = ternaries.size() - 1; i >= 0; i--) {
            ConditionalExpr ternary = ternaries.get(i);
            if (!isAttached(ternary, root)) {
                continue;
            }
            Expression cond = unwrapParens(ternary.getCondition());
            if (!(cond instanceof UnaryExpr unary)
                    || unary.getOperator() != UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                continue;
            }
            Expression positive = unwrapParens(unary.getExpression());
            if (positive instanceof UnaryExpr nested
                    && nested.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                continue;
            }
            Expression newCond = (positive instanceof AssignExpr
                    || positive instanceof ConditionalExpr)
                            ? new EnclosedExpr(positive.clone())
                            : positive.clone();
            Expression oldThen = ternary.getThenExpr().clone();
            Expression oldElse = ternary.getElseExpr().clone();
            ternary.setCondition(newCond);
            ternary.setThenExpr(oldElse);
            ternary.setElseExpr(oldThen);
            changes++;
        }
        return changes;
    }

    private static int normalizeReversedForLoopBounds(BlockStmt root) {
        int changes = 0;
        for (ForStmt forStmt : root.findAll(ForStmt.class)) {
            if (!isAttached(forStmt, root) || forStmt.getCompare().isEmpty()
                    || forStmt.getInitialization().size() != 1 || forStmt.getUpdate().size() != 1) {
                continue;
            }
            Expression initExpr = forStmt.getInitialization().get(0);
            if (!(initExpr instanceof VariableDeclarationExpr varDecl)
                    || varDecl.getVariables().size() != 1) {
                continue;
            }
            String loopVar = varDecl.getVariable(0).getNameAsString();
            if (!isSimpleStepUpdate(forStmt.getUpdate().get(0), loopVar)) {
                continue;
            }
            Expression compare = unwrapParens(forStmt.getCompare().get());
            if (!(compare instanceof BinaryExpr binary)) {
                continue;
            }
            BinaryExpr.Operator flipped = flipComparisonOperator(binary.getOperator());
            if (flipped == null) {
                continue;
            }
            Expression right = unwrapParens(binary.getRight());
            if (!(right instanceof NameExpr rightName)
                    || !loopVar.equals(rightName.getNameAsString())) {
                continue;
            }
            Expression left = binary.getLeft();
            if (containsNameReference(left, loopVar) || !isSideEffectFreeExpr(left)) {
                continue;
            }
            forStmt.setCompare(new BinaryExpr(right.clone(), left.clone(), flipped));
            changes++;
        }
        return changes;
    }

    private static boolean isSimpleStepUpdate(Expression update, String varName) {
        Expression unwrapped = unwrapParens(update);
        if (unwrapped instanceof UnaryExpr unary) {
            UnaryExpr.Operator op = unary.getOperator();
            boolean isIncDec = op == UnaryExpr.Operator.PREFIX_INCREMENT
                    || op == UnaryExpr.Operator.POSTFIX_INCREMENT
                    || op == UnaryExpr.Operator.PREFIX_DECREMENT
                    || op == UnaryExpr.Operator.POSTFIX_DECREMENT;
            return isIncDec && unary.getExpression() instanceof NameExpr name
                    && varName.equals(name.getNameAsString());
        }
        if (unwrapped instanceof AssignExpr assign
                && (assign.getOperator() == AssignExpr.Operator.PLUS
                        || assign.getOperator() == AssignExpr.Operator.MINUS)) {
            return assign.getTarget() instanceof NameExpr name
                    && varName.equals(name.getNameAsString())
                    && isSideEffectFreeExpr(assign.getValue());
        }
        return false;
    }

    private static BinaryExpr.Operator flipComparisonOperator(BinaryExpr.Operator op) {
        return switch (op) {
            case GREATER -> BinaryExpr.Operator.LESS;
            case GREATER_EQUALS -> BinaryExpr.Operator.LESS_EQUALS;
            case LESS -> BinaryExpr.Operator.GREATER;
            case LESS_EQUALS -> BinaryExpr.Operator.GREATER_EQUALS;
            default -> null;
        };
    }

    private static int removeDeadPureBooleanBranches(Node scopeRoot, BlockStmt root) {
        int changes = 0;
        List<BlockStmt> blocks = new ArrayList<>();
        blocks.add(root);
        blocks.addAll(root.findAll(BlockStmt.class));
        for (int b = blocks.size() - 1; b >= 0; b--) {
            BlockStmt block = blocks.get(b);
            if (!isAttached(block, root)) {
                continue;
            }
            NodeList<Statement> stmts = block.getStatements();
            for (int i = stmts.size() - 1; i >= 0; i--) {
                if (!(stmts.get(i) instanceof IfStmt ifStmt)) {
                    continue;
                }
                if (!isStrictlyPureBooleanCondition(ifStmt.getCondition())) {
                    continue;
                }
                if (!isSingleUnusedBooleanLiteralDecl(scopeRoot, ifStmt.getThenStmt())) {
                    continue;
                }
                if (ifStmt.getElseStmt().isPresent() && !isSingleUnusedBooleanLiteralDecl(scopeRoot,
                        ifStmt.getElseStmt().get())) {
                    continue;
                }
                stmts.remove(i);
                changes++;
            }
        }
        return changes;
    }

    private static boolean isStrictlyPureBooleanCondition(Expression expr) {
        if (!expr.findAll(MethodCallExpr.class).isEmpty()
                || !expr.findAll(ObjectCreationExpr.class).isEmpty()
                || !expr.findAll(AssignExpr.class).isEmpty()
                || !expr.findAll(ArrayAccessExpr.class).isEmpty()) {
            return false;
        }
        for (UnaryExpr unary : expr.findAll(UnaryExpr.class)) {
            UnaryExpr.Operator op = unary.getOperator();
            if (op == UnaryExpr.Operator.PREFIX_INCREMENT
                    || op == UnaryExpr.Operator.POSTFIX_INCREMENT
                    || op == UnaryExpr.Operator.PREFIX_DECREMENT
                    || op == UnaryExpr.Operator.POSTFIX_DECREMENT) {
                return false;
            }
        }
        for (BinaryExpr binary : expr.findAll(BinaryExpr.class)) {
            BinaryExpr.Operator op = binary.getOperator();
            if (op == BinaryExpr.Operator.DIVIDE || op == BinaryExpr.Operator.REMAINDER) {
                return false;
            }
        }
        for (FieldAccessExpr fieldAccess : expr.findAll(FieldAccessExpr.class)) {
            if (!(fieldAccess.getScope() instanceof ThisExpr)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSingleUnusedBooleanLiteralDecl(Node scopeRoot, Statement stmt) {
        Statement inner = stmt;
        if (inner instanceof BlockStmt block) {
            if (block.getStatements().size() != 1) {
                return false;
            }
            inner = block.getStatement(0);
        }
        if (!(inner instanceof ExpressionStmt exprStmt)
                || !(exprStmt.getExpression() instanceof VariableDeclarationExpr decl)
                || decl.getVariables().size() != 1) {
            return false;
        }
        if (!(decl.getElementType() instanceof PrimitiveType primitive)
                || primitive.getType() != PrimitiveType.Primitive.BOOLEAN) {
            return false;
        }
        VariableDeclarator vd = decl.getVariable(0);
        if (vd.getInitializer().isEmpty()
                || !(unwrapParens(vd.getInitializer().get()) instanceof BooleanLiteralExpr)) {
            return false;
        }
        return countNameReferences(scopeRoot, vd.getNameAsString()) == 0;
    }

    private static int simplifyConstantReturnTernaries(Node scopeRoot, BlockStmt root) {
        int changes = 0;
        List<BlockStmt> blocks = new ArrayList<>();
        blocks.add(root);
        blocks.addAll(root.findAll(BlockStmt.class));
        for (int b = blocks.size() - 1; b >= 0; b--) {
            BlockStmt block = blocks.get(b);
            if (!isAttached(block, root)) {
                continue;
            }
            NodeList<Statement> stmts = block.getStatements();
            for (int i = 0; i < stmts.size() - 1; i++) {
                if (!(stmts.get(i) instanceof ExpressionStmt assignStmt)
                        || !(assignStmt.getExpression() instanceof AssignExpr assign)
                        || assign.getOperator() != AssignExpr.Operator.ASSIGN
                        || !(assign.getTarget() instanceof NameExpr target) || !(unwrapParens(
                                assign.getValue()) instanceof BooleanLiteralExpr boolLit)) {
                    continue;
                }
                if (!(stmts.get(i + 1) instanceof ReturnStmt retStmt)
                        || retStmt.getExpression().isEmpty() || !(unwrapParens(retStmt
                                .getExpression().get()) instanceof ConditionalExpr ternary)) {
                    continue;
                }
                String varName = target.getNameAsString();
                if (!(unwrapParens(ternary.getCondition()) instanceof NameExpr condName)
                        || !varName.equals(condName.getNameAsString())) {
                    continue;
                }
                if (containsNameReference(ternary.getThenExpr(), varName)
                        || containsNameReference(ternary.getElseExpr(), varName)) {
                    continue;
                }
                Expression chosen = boolLit.getValue()
                        ? ternary.getThenExpr().clone()
                        : ternary.getElseExpr().clone();
                retStmt.setExpression(chosen);
                stmts.remove(i);
                changes++;
                break;
            }
        }

        for (VariableDeclarationExpr decl : new ArrayList<>(
                root.findAll(VariableDeclarationExpr.class))) {
            if (!isAttached(decl, root) || decl.getVariables().size() != 1) {
                continue;
            }
            if (!(decl.getElementType() instanceof PrimitiveType primitive)
                    || primitive.getType() != PrimitiveType.Primitive.BOOLEAN) {
                continue;
            }
            VariableDeclarator vd = decl.getVariable(0);
            if (vd.getInitializer().isEmpty() || !(unwrapParens(
                    vd.getInitializer().get()) instanceof BooleanLiteralExpr boolLit)) {
                continue;
            }
            String varName = vd.getNameAsString();
            if (isAssignedAnywhere(scopeRoot, varName)) {
                continue;
            }
            List<NameExpr> refs = findNameReferences(scopeRoot, varName);
            if (refs.isEmpty()) {
                if (decl.getParentNode().isPresent()
                        && decl.getParentNode().get() instanceof ExpressionStmt stmt
                        && stmt.getParentNode().isPresent()
                        && stmt.getParentNode().get() instanceof BlockStmt parentBlock) {
                    parentBlock.remove(stmt);
                    changes++;
                }
                continue;
            }
            boolean allTernaryConds = true;
            for (NameExpr ref : refs) {
                if (ref.getParentNode().isEmpty()
                        || !(ref.getParentNode().get() instanceof ConditionalExpr ternary)
                        || !sameInstance(ternary.getCondition(), ref)
                        || containsNameReference(ternary.getThenExpr(), varName)
                        || containsNameReference(ternary.getElseExpr(), varName)) {
                    allTernaryConds = false;
                    break;
                }
            }
            if (!allTernaryConds) {
                continue;
            }
            for (NameExpr ref : refs) {
                ConditionalExpr ternary = (ConditionalExpr) ref.getParentNode().orElseThrow();
                Expression chosen = boolLit.getValue()
                        ? ternary.getThenExpr().clone()
                        : ternary.getElseExpr().clone();
                ternary.replace(chosen);
                changes++;
            }
            if (decl.getParentNode().isPresent()
                    && decl.getParentNode().get() instanceof ExpressionStmt stmt
                    && stmt.getParentNode().isPresent()
                    && stmt.getParentNode().get() instanceof BlockStmt parentBlock) {
                parentBlock.remove(stmt);
                changes++;
            }
        }
        return changes;
    }

    private static boolean isAssignedAnywhere(Node root, String varName) {
        for (AssignExpr assign : root.findAll(AssignExpr.class)) {
            if (assign.getTarget() instanceof NameExpr name
                    && varName.equals(name.getNameAsString())) {
                return true;
            }
        }
        return false;
    }

    private static List<NameExpr> findNameReferences(Node root, String varName) {
        List<NameExpr> refs = new ArrayList<>();
        for (NameExpr name : root.findAll(NameExpr.class)) {
            if (varName.equals(name.getNameAsString())) {
                refs.add(name);
            }
        }
        return refs;
    }

    private static boolean containsNameReference(Node root, String varName) {
        for (NameExpr name : root.findAll(NameExpr.class)) {
            if (varName.equals(name.getNameAsString())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSideEffectFreeExpr(Expression expr) {
        if (!expr.findAll(MethodCallExpr.class).isEmpty()
                || !expr.findAll(ObjectCreationExpr.class).isEmpty()
                || !expr.findAll(AssignExpr.class).isEmpty()) {
            return false;
        }
        for (UnaryExpr unary : expr.findAll(UnaryExpr.class)) {
            UnaryExpr.Operator op = unary.getOperator();
            if (op == UnaryExpr.Operator.PREFIX_INCREMENT
                    || op == UnaryExpr.Operator.POSTFIX_INCREMENT
                    || op == UnaryExpr.Operator.PREFIX_DECREMENT
                    || op == UnaryExpr.Operator.POSTFIX_DECREMENT) {
                return false;
            }
        }
        return true;
    }

    private static int normalizeIfElseBlocks(BlockStmt root) {
        int changes = 0;
        List<IfStmt> ifStmts = root.findAll(IfStmt.class);
        for (int i = ifStmts.size() - 1; i >= 0; i--) {
            IfStmt ifStmt = ifStmts.get(i);
            if (!isAttached(ifStmt, root) || ifStmt.getElseStmt().isEmpty()) {
                continue;
            }

            Statement elseStmt = ifStmt.getElseStmt().get();
            if (elseStmt instanceof BlockStmt elseBlock && elseBlock.getStatements().size() == 1
                    && elseBlock.getStatement(0) instanceof IfStmt nestedIf) {
                ifStmt.setElseStmt(nestedIf.clone());
                changes++;
                elseStmt = ifStmt.getElseStmt().get();
            }

            Optional<Expression> positiveCond = invertNegatedCondition(ifStmt.getCondition());
            if (positiveCond.isPresent()) {
                Statement oldThen = ifStmt.getThenStmt().clone();
                Statement oldElse = elseStmt.clone();
                BlockStmt newThen = asBlock(oldElse);
                Statement newElse = unwrapSingleIfBlock(oldThen);
                ifStmt.setCondition(positiveCond.get());
                ifStmt.setThenStmt(newThen);
                ifStmt.setElseStmt(newElse);
                changes++;
                continue;
            }

            changes += splitTrailingEqualityReturnTernary(ifStmt);
        }
        return changes;
    }

    private static int splitTrailingEqualityReturnTernary(IfStmt ifStmt) {
        if (ifStmt.getElseStmt().isEmpty()) {
            return 0;
        }
        Optional<EqualityMatch> headMatch = matchEqualityCondition(ifStmt.getCondition());
        if (headMatch.isEmpty()) {
            return 0;
        }
        Statement elseStmt = ifStmt.getElseStmt().get();
        ReturnStmt returnStmt = extractSingleReturn(elseStmt);
        if (returnStmt == null || returnStmt.getExpression().isEmpty()) {
            return 0;
        }
        Expression expr = unwrapParens(returnStmt.getExpression().get());
        if (!(expr instanceof ConditionalExpr ternary)) {
            return 0;
        }
        Optional<EqualityMatch> ternaryEq = matchEqualityCondition(ternary.getCondition());
        if (ternaryEq.isPresent()
                && ternaryEq.get().selector().equals(headMatch.get().selector())) {
            BlockStmt matchBlock = new BlockStmt();
            matchBlock.addStatement(new ReturnStmt(ternary.getThenExpr().clone()));
            BlockStmt defaultBlock = new BlockStmt();
            defaultBlock.addStatement(new ReturnStmt(ternary.getElseExpr().clone()));
            ifStmt.setElseStmt(
                    new IfStmt(ternary.getCondition().clone(), matchBlock, defaultBlock));
            return 1;
        }
        Optional<Expression> inverted = invertNegatedCondition(ternary.getCondition());
        if (inverted.isPresent()) {
            Optional<EqualityMatch> invertedEq = matchEqualityCondition(inverted.get());
            if (invertedEq.isPresent()
                    && invertedEq.get().selector().equals(headMatch.get().selector())) {
                BlockStmt matchBlock = new BlockStmt();
                matchBlock.addStatement(new ReturnStmt(ternary.getElseExpr().clone()));
                BlockStmt defaultBlock = new BlockStmt();
                defaultBlock.addStatement(new ReturnStmt(ternary.getThenExpr().clone()));
                ifStmt.setElseStmt(new IfStmt(inverted.get(), matchBlock, defaultBlock));
                return 1;
            }
        }
        return 0;
    }

    private static int unwrapRedundantElseBlocks(BlockStmt root) {
        int changes = 0;
        List<BlockStmt> blocks = new ArrayList<>();
        blocks.add(root);
        blocks.addAll(root.findAll(BlockStmt.class));
        for (int b = blocks.size() - 1; b >= 0; b--) {
            BlockStmt block = blocks.get(b);
            if (!isAttached(block, root)) {
                continue;
            }
            NodeList<Statement> stmts = block.getStatements();
            for (int i = 0; i < stmts.size(); i++) {
                if (!(stmts.get(i) instanceof IfStmt headIf)) {
                    continue;
                }
                IfStmt tailIf = findAbruptChainTailWithElseBlock(headIf);
                if (tailIf == null) {
                    continue;
                }
                BlockStmt elseBlock = (BlockStmt) tailIf.getElseStmt().orElseThrow();
                if (!shouldUnwrapElseBlock(headIf, elseBlock)) {
                    continue;
                }
                if (hasDeclarationConflict(elseBlock, stmts, i + 1)) {
                    continue;
                }
                tailIf.removeElseStmt();
                List<Statement> moved = new ArrayList<>();
                for (Statement stmt : elseBlock.getStatements()) {
                    moved.add(stmt.clone());
                }
                int insertAt = i + 1;
                for (Statement stmt : moved) {
                    stmts.add(insertAt++, stmt);
                }
                changes++;
            }
        }
        return changes;
    }

    private static IfStmt findAbruptChainTailWithElseBlock(IfStmt head) {
        IfStmt cursor = head;
        while (true) {
            if (!alwaysCompletesAbruptly(cursor.getThenStmt())) {
                return null;
            }
            Optional<Statement> elseOpt = cursor.getElseStmt();
            if (elseOpt.isEmpty()) {
                return null;
            }
            Statement elseStmt = elseOpt.get();
            if (elseStmt instanceof IfStmt nextIf) {
                cursor = nextIf;
            } else if (elseStmt instanceof BlockStmt) {
                return cursor;
            } else {
                return null;
            }
        }
    }

    private static boolean shouldUnwrapElseBlock(IfStmt headIf, BlockStmt elseBlock) {
        if (!elseBlock.findAll(IfStmt.class).isEmpty()) {
            return true;
        }
        if (isPureIntEqualityChainWithoutDefault(headIf) && elseBlock.getStatements().size() <= 3) {
            return false;
        }
        return elseBlock.getStatements().size() > 1;
    }

    private static boolean isPureIntEqualityChainWithoutDefault(IfStmt head) {
        Expression selector = null;
        int branches = 0;
        IfStmt cursor = head;
        while (cursor != null) {
            Optional<EqualityMatch> match = matchEqualityCondition(cursor.getCondition());
            if (match.isEmpty()) {
                return false;
            }
            if (selector == null) {
                selector = match.get().selector();
            } else if (!selector.equals(match.get().selector())) {
                return false;
            }
            branches++;
            Optional<Statement> elseOpt = cursor.getElseStmt();
            if (elseOpt.isPresent() && elseOpt.get() instanceof IfStmt next) {
                cursor = next;
            } else {
                cursor = null;
            }
        }
        return branches >= 2;
    }

    private static int unwrapInvertedEarlyReturnGuards(Node scopeRoot, BlockStmt root) {
        int changes = 0;
        List<BlockStmt> blocks = new ArrayList<>();
        blocks.add(root);
        blocks.addAll(root.findAll(BlockStmt.class));
        for (int b = blocks.size() - 1; b >= 0; b--) {
            BlockStmt block = blocks.get(b);
            if (!isAttached(block, root)) {
                continue;
            }
            NodeList<Statement> stmts = block.getStatements();
            for (int i = 0; i < stmts.size() - 1; i++) {
                if (!(stmts.get(i) instanceof IfStmt ifStmt)) {
                    continue;
                }
                if (ifStmt.getElseStmt().isPresent()) {
                    continue;
                }
                Optional<Expression> positiveCond = invertNegatedCondition(ifStmt.getCondition());
                if (positiveCond.isEmpty()) {
                    continue;
                }
                if (!(ifStmt.getThenStmt() instanceof BlockStmt thenBlock)) {
                    continue;
                }
                if (!alwaysExitsMethod(thenBlock)) {
                    continue;
                }
                if (thenBlock.findAll(IfStmt.class).isEmpty()) {
                    continue;
                }

                List<Statement> tail = new ArrayList<>();
                for (int k = i + 1; k < stmts.size(); k++) {
                    tail.add(stmts.get(k));
                }
                boolean tailExits = alwaysExitsMethod(tail);
                if (!tailExits && !isVoidMethodTail(scopeRoot, block)) {
                    continue;
                }

                BlockStmt newThen = new BlockStmt();
                for (Statement tailStmt : tail) {
                    newThen.addStatement(tailStmt.clone());
                }
                if (!tailExits) {
                    newThen.addStatement(new ReturnStmt());
                }

                List<Statement> unwrapped = new ArrayList<>();
                for (Statement inner : thenBlock.getStatements()) {
                    unwrapped.add(inner.clone());
                }

                ifStmt.setCondition(positiveCond.get());
                ifStmt.setThenStmt(newThen);
                while (stmts.size() > i + 1) {
                    stmts.remove(stmts.size() - 1);
                }
                for (Statement stmt : unwrapped) {
                    stmts.add(stmt);
                }
                changes++;
                break;
            }
        }
        return changes;
    }

    private static int dropRedundantVoidTailReturns(Node scopeRoot, BlockStmt root) {
        if (!isVoidCallable(scopeRoot)) {
            return 0;
        }
        int changes = 0;
        List<BlockStmt> blocks = new ArrayList<>();
        blocks.add(root);
        blocks.addAll(root.findAll(BlockStmt.class));
        for (int b = blocks.size() - 1; b >= 0; b--) {
            BlockStmt block = blocks.get(b);
            if (!isAttached(block, root) || !isVoidMethodTail(scopeRoot, block)) {
                continue;
            }
            NodeList<Statement> stmts = block.getStatements();
            if (stmts.size() >= 2 && stmts.get(stmts.size() - 1) instanceof ReturnStmt ret
                    && ret.getExpression().isEmpty()) {
                stmts.remove(stmts.size() - 1);
                changes++;
            }
        }
        return changes;
    }

    private static int foldSequentialEqualityReturns(Node scopeRoot, BlockStmt root) {
        int changes = 0;
        List<BlockStmt> blocks = new ArrayList<>();
        blocks.add(root);
        blocks.addAll(root.findAll(BlockStmt.class));
        for (int b = blocks.size() - 1; b >= 0; b--) {
            BlockStmt block = blocks.get(b);
            if (!isAttached(block, root)) {
                continue;
            }
            NodeList<Statement> stmts = block.getStatements();
            int i = 0;
            while (i < stmts.size() - 1) {
                if (!(stmts.get(i) instanceof IfStmt firstIf) || firstIf.getElseStmt().isPresent()
                        || !alwaysExitsMethod(firstIf.getThenStmt())) {
                    i++;
                    continue;
                }
                Optional<EqualityMatch> firstMatch = matchEqualityCondition(firstIf.getCondition());
                if (firstMatch.isEmpty()) {
                    i++;
                    continue;
                }
                Expression selector = firstMatch.get().selector();
                Optional<PrimitiveType.Primitive> selectorType = resolveSwitchableSelectorType(
                        selector, firstIf, scopeRoot);
                if (selectorType.isEmpty()) {
                    i++;
                    continue;
                }

                Set<Integer> seenValues = new HashSet<>(firstMatch.get().values());
                int end = i;
                while (end + 1 < stmts.size() && stmts.get(end + 1) instanceof IfStmt nextIf) {
                    if (nextIf.getElseStmt().isPresent()) {
                        Optional<Set<Integer>> tailValues = collectChainValues(nextIf, selector,
                                seenValues);
                        if (tailValues.isPresent()) {
                            seenValues.addAll(tailValues.get());
                            end++;
                        }
                        break;
                    }
                    Optional<EqualityMatch> nextMatch = matchEqualityCondition(
                            nextIf.getCondition());
                    if (nextMatch.isEmpty() || !selector.equals(nextMatch.get().selector())
                            || !disjoint(seenValues, nextMatch.get().values())) {
                        break;
                    }
                    seenValues.addAll(nextMatch.get().values());
                    end++;
                    if (!alwaysExitsMethod(nextIf.getThenStmt())) {
                        break;
                    }
                }

                boolean feedsEnclosingSameSelector = isElseOfSameSelector(block, selector);
                if (end > i
                        && (seenValues.size() >= MIN_SWITCH_CASES || feedsEnclosingSameSelector)) {
                    IfStmt chained = (IfStmt) stmts.get(end).clone();
                    for (int k = end - 1; k >= i; k--) {
                        IfStmt prev = (IfStmt) stmts.get(k).clone();
                        prev.setElseStmt(chained);
                        chained = prev;
                    }
                    stmts.set(i, chained);
                    for (int k = end; k > i; k--) {
                        stmts.remove(k);
                    }
                    changes++;
                }
                i++;
            }
        }
        return changes;
    }

    private static int recoverSwitches(Node scopeRoot, BlockStmt root) {
        int changes = 0;
        List<IfStmt> ifStmts = root.findAll(IfStmt.class);
        for (int i = ifStmts.size() - 1; i >= 0; i--) {
            IfStmt head = ifStmts.get(i);
            if (!isAttached(head, root) || isElseBranchOfIf(head)) {
                continue;
            }
            Optional<SwitchStmt> synthesized = tryBuildSwitch(scopeRoot, head);
            if (synthesized.isPresent()) {
                head.replace(synthesized.get());
                changes++;
            }
        }
        return changes;
    }

    private static Optional<SwitchStmt> tryBuildSwitch(Node scopeRoot, IfStmt head) {
        Optional<EqualityMatch> firstMatch = matchEqualityCondition(head.getCondition());
        if (firstMatch.isEmpty()) {
            return Optional.empty();
        }
        Expression selector = firstMatch.get().selector();
        Optional<PrimitiveType.Primitive> selectorTypeOpt = resolveSwitchableSelectorType(selector,
                head, scopeRoot);
        if (selectorTypeOpt.isEmpty()) {
            return Optional.empty();
        }
        PrimitiveType.Primitive selectorType = selectorTypeOpt.get();

        List<CaseBranch> branches = new ArrayList<>();
        Set<Integer> seenValues = new HashSet<>();
        Statement defaultBranch = null;

        IfStmt cursor = head;
        while (cursor != null) {
            Optional<EqualityMatch> match = matchEqualityCondition(cursor.getCondition());
            if (match.isEmpty() || !selector.equals(match.get().selector())) {
                return Optional.empty();
            }
            for (int val : match.get().values()) {
                if (!fitsInPrimitiveType(val, selectorType) || !seenValues.add(val)) {
                    return Optional.empty();
                }
            }
            Statement thenStmt = cursor.getThenStmt();
            if (containsUncontainedUnlabeledBreak(thenStmt)) {
                return Optional.empty();
            }
            branches.add(new CaseBranch(match.get().labelExprs(), asBlock(thenStmt.clone())));

            Optional<Statement> elseOpt = cursor.getElseStmt();
            if (elseOpt.isEmpty()) {
                cursor = null;
            } else if (elseOpt.get() instanceof IfStmt nextIf) {
                cursor = nextIf;
            } else {
                Statement elseStmt = elseOpt.get();
                if (containsUncontainedUnlabeledBreak(elseStmt)) {
                    return Optional.empty();
                }
                defaultBranch = elseStmt;
                cursor = null;
            }
        }

        if (seenValues.size() < MIN_SWITCH_CASES) {
            return Optional.empty();
        }

        NodeList<SwitchEntry> entries = new NodeList<>();
        for (CaseBranch branch : branches) {
            NodeList<Expression> labels = new NodeList<>();
            for (Expression label : branch.labelExprs()) {
                labels.add(label.clone());
            }
            entries.add(buildArrowSwitchEntry(labels, branch.body()));
        }

        if (defaultBranch != null) {
            entries.add(buildArrowSwitchEntry(new NodeList<>(), asBlock(defaultBranch.clone())));
        }

        return Optional.of(new SwitchStmt(selector.clone(), entries));
    }

    private static SwitchEntry buildArrowSwitchEntry(NodeList<Expression> labels, BlockStmt body) {
        NodeList<Statement> stmts = body.getStatements();
        if (stmts.size() == 1) {
            Statement only = stmts.get(0);
            if (only instanceof ExpressionStmt exprStmt
                    && !(exprStmt.getExpression() instanceof VariableDeclarationExpr)) {
                return new SwitchEntry(labels, SwitchEntry.Type.EXPRESSION,
                        new NodeList<>(only.clone()));
            }
            if (only instanceof ThrowStmt) {
                return new SwitchEntry(labels, SwitchEntry.Type.THROWS_STATEMENT,
                        new NodeList<>(only.clone()));
            }
        }
        return new SwitchEntry(labels, SwitchEntry.Type.BLOCK, new NodeList<>(body.clone()));
    }

    private static int inlineSyntheticSwitchCopies(Node scopeRoot, BlockStmt root) {
        int changes = 0;
        List<BlockStmt> blocks = new ArrayList<>();
        blocks.add(root);
        blocks.addAll(root.findAll(BlockStmt.class));
        for (int b = blocks.size() - 1; b >= 0; b--) {
            BlockStmt block = blocks.get(b);
            if (!isAttached(block, root)) {
                continue;
            }
            NodeList<Statement> stmts = block.getStatements();
            for (int i = 0; i < stmts.size() - 1; i++) {
                if (!(stmts.get(i) instanceof ExpressionStmt exprStmt)
                        || !(exprStmt.getExpression() instanceof VariableDeclarationExpr varDecl)
                        || varDecl.getVariables().size() != 1) {
                    continue;
                }
                if (!(stmts.get(i + 1) instanceof SwitchStmt switchStmt)
                        || !(switchStmt.getSelector() instanceof NameExpr selectorName)) {
                    continue;
                }
                VariableDeclarator declarator = varDecl.getVariable(0);
                String tmpName = declarator.getNameAsString();
                if (!tmpName.equals(selectorName.getNameAsString())
                        || declarator.getInitializer().isEmpty()) {
                    continue;
                }
                Expression init = unwrapParens(declarator.getInitializer().get());
                if (!isSimpleSelectorExpr(init)) {
                    continue;
                }
                Optional<PrimitiveType.Primitive> srcType = resolveSwitchableSelectorType(init,
                        exprStmt, scopeRoot);
                if (srcType.isEmpty() || !allSwitchLabelsFit(switchStmt, srcType.get())) {
                    continue;
                }
                if (countNameReferences(scopeRoot, tmpName) != 1) {
                    continue;
                }
                switchStmt.setSelector(init.clone());
                stmts.remove(i);
                changes++;
                break;
            }
        }
        return changes;
    }

    private static boolean allSwitchLabelsFit(SwitchStmt switchStmt,
            PrimitiveType.Primitive targetType) {
        for (SwitchEntry entry : switchStmt.getEntries()) {
            for (Expression label : entry.getLabels()) {
                Optional<Integer> value = extractIntOrCharConstant(label);
                if (value.isEmpty() || !fitsInPrimitiveType(value.get(), targetType)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static int countNameReferences(Node root, String varName) {
        int count = 0;
        for (NameExpr name : root.findAll(NameExpr.class)) {
            if (varName.equals(name.getNameAsString())) {
                count++;
            }
        }
        return count;
    }

    private static Optional<Expression> invertNegatedCondition(Expression cond) {
        Expression unwrapped = unwrapParens(cond);
        if (unwrapped instanceof BinaryExpr binary) {
            if (binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS) {
                return Optional.of(new BinaryExpr(binary.getLeft().clone(),
                        binary.getRight().clone(), BinaryExpr.Operator.EQUALS));
            }
            if (binary.getOperator() == BinaryExpr.Operator.AND) {
                Optional<Expression> leftPos = invertNegatedCondition(binary.getLeft());
                Optional<Expression> rightPos = invertNegatedCondition(binary.getRight());
                if (leftPos.isPresent() && rightPos.isPresent()) {
                    return Optional.of(
                            new BinaryExpr(leftPos.get(), rightPos.get(), BinaryExpr.Operator.OR));
                }
            }
        }
        if (unwrapped instanceof UnaryExpr unary
                && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            Expression inner = unwrapParens(unary.getExpression());
            if (inner instanceof UnaryExpr nested
                    && nested.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                return Optional.empty();
            }
            return Optional.of(inner.clone());
        }
        return Optional.empty();
    }

    private static Optional<EqualityMatch> matchEqualityCondition(Expression cond) {
        Expression unwrapped = unwrapParens(cond);
        if (unwrapped instanceof BinaryExpr binary) {
            if (binary.getOperator() == BinaryExpr.Operator.EQUALS) {
                return matchSingleEquality(binary);
            }
            if (binary.getOperator() == BinaryExpr.Operator.OR) {
                Optional<EqualityMatch> left = matchEqualityCondition(binary.getLeft());
                Optional<EqualityMatch> right = matchEqualityCondition(binary.getRight());
                if (left.isEmpty() || right.isEmpty()
                        || !left.get().selector().equals(right.get().selector())) {
                    return Optional.empty();
                }
                List<Integer> values = new ArrayList<>(left.get().values());
                List<Expression> exprs = new ArrayList<>(left.get().labelExprs());
                Set<Integer> seen = new HashSet<>(values);
                for (int i = 0; i < right.get().values().size(); i++) {
                    int val = right.get().values().get(i);
                    if (!seen.add(val)) {
                        return Optional.empty();
                    }
                    values.add(val);
                    exprs.add(right.get().labelExprs().get(i));
                }
                return Optional.of(new EqualityMatch(left.get().selector(), values, exprs));
            }
        }
        return Optional.empty();
    }

    private static Optional<EqualityMatch> matchSingleEquality(BinaryExpr eq) {
        Expression left = unwrapParens(eq.getLeft());
        Expression right = unwrapParens(eq.getRight());

        Optional<Integer> rightConst = extractIntOrCharConstant(right);
        if (rightConst.isPresent() && isSimpleSelectorExpr(left)) {
            return Optional
                    .of(new EqualityMatch(left, List.of(rightConst.get()), List.of(right.clone())));
        }
        Optional<Integer> leftConst = extractIntOrCharConstant(left);
        if (leftConst.isPresent() && isSimpleSelectorExpr(right)) {
            return Optional
                    .of(new EqualityMatch(right, List.of(leftConst.get()), List.of(left.clone())));
        }
        return Optional.empty();
    }

    private static boolean isSimpleSelectorExpr(Expression expr) {
        if (expr instanceof NameExpr) {
            return true;
        }
        return expr instanceof FieldAccessExpr fieldAccess
                && fieldAccess.getScope() instanceof ThisExpr;
    }

    private static Optional<Integer> extractIntOrCharConstant(Expression expr) {
        Expression unwrapped = unwrapParens(expr);
        if (unwrapped instanceof IntegerLiteralExpr lit) {
            try {
                return Optional.of(lit.asNumber().intValue());
            } catch (NumberFormatException ignored) {
                return Optional.empty();
            }
        }
        if (unwrapped instanceof CharLiteralExpr ch) {
            return Optional.of((int) ch.asChar());
        }
        if (unwrapped instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.MINUS
                && unary.getExpression() instanceof IntegerLiteralExpr lit) {
            try {
                String text = "-" + lit.getValue();
                return Optional.of(Integer.decode(text));
            } catch (NumberFormatException ignored) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private static Optional<PrimitiveType.Primitive> resolveSwitchableSelectorType(
            Expression selector, Node useSite, Node scopeRoot) {
        if (selector instanceof NameExpr nameExpr) {
            String target = nameExpr.getNameAsString();
            Node cursor = useSite;
            while (cursor != null) {
                if (cursor instanceof BlockStmt block) {
                    for (Statement stmt : block.getStatements()) {
                        if (isAncestorOrSame(stmt, useSite)) {
                            break;
                        }
                        if (stmt instanceof ExpressionStmt es
                                && es.getExpression() instanceof VariableDeclarationExpr decl) {
                            for (VariableDeclarator vd : decl.getVariables()) {
                                if (target.equals(vd.getNameAsString())) {
                                    return toSwitchablePrimitive(vd.getType());
                                }
                            }
                        }
                    }
                } else if (cursor instanceof ForStmt forStmt) {
                    for (Expression init : forStmt.getInitialization()) {
                        if (init instanceof VariableDeclarationExpr decl) {
                            for (VariableDeclarator vd : decl.getVariables()) {
                                if (target.equals(vd.getNameAsString())) {
                                    return toSwitchablePrimitive(vd.getType());
                                }
                            }
                        }
                    }
                } else if (cursor instanceof ForEachStmt forEach) {
                    VariableDeclarator vd = forEach.getVariableDeclarator();
                    if (target.equals(vd.getNameAsString())) {
                        return toSwitchablePrimitive(vd.getType());
                    }
                } else if (cursor instanceof CallableDeclaration<?> callable) {
                    for (Parameter param : callable.getParameters()) {
                        if (target.equals(param.getNameAsString())) {
                            return toSwitchablePrimitive(param.getType());
                        }
                    }
                    break;
                }
                if (sameInstance(cursor, scopeRoot)) {
                    break;
                }
                cursor = cursor.getParentNode().orElse(null);
            }
            return resolveFieldPrimitiveType(scopeRoot, target);
        }
        if (selector instanceof FieldAccessExpr fieldAccess
                && fieldAccess.getScope() instanceof ThisExpr) {
            return resolveFieldPrimitiveType(scopeRoot, fieldAccess.getNameAsString());
        }
        return Optional.empty();
    }

    private static Optional<PrimitiveType.Primitive> resolveFieldPrimitiveType(Node scopeRoot,
            String fieldName) {
        Node cursor = scopeRoot.getParentNode().orElse(null);
        while (cursor != null) {
            if (cursor instanceof ClassOrInterfaceDeclaration cls) {
                for (FieldDeclaration field : cls.getFields()) {
                    for (VariableDeclarator vd : field.getVariables()) {
                        if (fieldName.equals(vd.getNameAsString())) {
                            return toSwitchablePrimitive(vd.getType());
                        }
                    }
                }
                return Optional.empty();
            }
            cursor = cursor.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    private static Optional<PrimitiveType.Primitive> toSwitchablePrimitive(Type type) {
        if (!(type instanceof PrimitiveType primitive)) {
            return Optional.empty();
        }
        return switch (primitive.getType()) {
            case INT, CHAR, SHORT, BYTE -> Optional.of(primitive.getType());
            default -> Optional.empty();
        };
    }

    private static boolean fitsInPrimitiveType(int value, PrimitiveType.Primitive type) {
        return switch (type) {
            case BYTE -> value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE;
            case SHORT -> value >= Short.MIN_VALUE && value <= Short.MAX_VALUE;
            case CHAR -> value >= Character.MIN_VALUE && value <= Character.MAX_VALUE;
            case INT -> true;
            default -> false;
        };
    }

    private static boolean alwaysCompletesAbruptly(Statement stmt) {
        if (stmt instanceof ReturnStmt || stmt instanceof ThrowStmt || stmt instanceof BreakStmt
                || stmt instanceof ContinueStmt) {
            return true;
        }
        if (stmt instanceof BlockStmt block) {
            for (Statement s : block.getStatements()) {
                if (alwaysCompletesAbruptly(s)) {
                    return true;
                }
            }
            return false;
        }
        if (stmt instanceof IfStmt ifStmt) {
            return ifStmt.getElseStmt().isPresent() && alwaysCompletesAbruptly(ifStmt.getThenStmt())
                    && alwaysCompletesAbruptly(ifStmt.getElseStmt().get());
        }
        if (stmt instanceof SynchronizedStmt syncStmt) {
            return alwaysCompletesAbruptly(syncStmt.getBody());
        }
        if (stmt instanceof TryStmt tryStmt) {
            if (tryStmt.getFinallyBlock().isPresent()
                    && alwaysCompletesAbruptly(tryStmt.getFinallyBlock().get())) {
                return true;
            }
            if (!alwaysCompletesAbruptly(tryStmt.getTryBlock())) {
                return false;
            }
            for (CatchClause cc : tryStmt.getCatchClauses()) {
                if (!alwaysCompletesAbruptly(cc.getBody())) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean alwaysExitsMethod(Statement stmt) {
        if (stmt instanceof ReturnStmt || stmt instanceof ThrowStmt) {
            return true;
        }
        if (stmt instanceof BlockStmt block) {
            return alwaysExitsMethod(block.getStatements());
        }
        if (stmt instanceof IfStmt ifStmt) {
            return ifStmt.getElseStmt().isPresent() && alwaysExitsMethod(ifStmt.getThenStmt())
                    && alwaysExitsMethod(ifStmt.getElseStmt().get());
        }
        if (stmt instanceof SynchronizedStmt syncStmt) {
            return alwaysExitsMethod(syncStmt.getBody());
        }
        if (stmt instanceof TryStmt tryStmt) {
            if (tryStmt.getFinallyBlock().isPresent()
                    && alwaysExitsMethod(tryStmt.getFinallyBlock().get())) {
                return true;
            }
            if (!alwaysExitsMethod(tryStmt.getTryBlock())) {
                return false;
            }
            for (CatchClause cc : tryStmt.getCatchClauses()) {
                if (!alwaysExitsMethod(cc.getBody())) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean alwaysExitsMethod(List<Statement> stmts) {
        for (Statement stmt : stmts) {
            if (alwaysExitsMethod(stmt)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isVoidCallable(Node scopeRoot) {
        if (scopeRoot instanceof ConstructorDeclaration) {
            return true;
        }
        return scopeRoot instanceof MethodDeclaration method
                && method.getType() instanceof VoidType;
    }

    private static boolean isVoidMethodTail(Node scopeRoot, BlockStmt block) {
        if (!isVoidCallable(scopeRoot)) {
            return false;
        }
        Node cursor = block;
        while (cursor != null) {
            Optional<Node> parentOpt = cursor.getParentNode();
            if (parentOpt.isEmpty()) {
                return false;
            }
            Node parent = parentOpt.get();
            if (sameInstance(parent, scopeRoot)) {
                return true;
            }
            if (parent instanceof IfStmt) {
                cursor = parent;
            } else if (parent instanceof BlockStmt parentBlock) {
                NodeList<Statement> parentStmts = parentBlock.getStatements();
                if (parentStmts.isEmpty()
                        || !sameInstance(parentStmts.get(parentStmts.size() - 1), cursor)) {
                    return false;
                }
                cursor = parentBlock;
            } else {
                return false;
            }
        }
        return false;
    }

    private static boolean containsUncontainedUnlabeledBreak(Statement root) {
        for (BreakStmt br : root.findAll(BreakStmt.class)) {
            if (br.getLabel().isPresent()) {
                continue;
            }
            boolean contained = false;
            Node cursor = br.getParentNode().orElse(null);
            while (cursor != null && !sameInstance(cursor, root)) {
                if (cursor instanceof ForStmt || cursor instanceof ForEachStmt
                        || cursor instanceof WhileStmt || cursor instanceof DoStmt
                        || cursor instanceof SwitchStmt) {
                    contained = true;
                    break;
                }
                cursor = cursor.getParentNode().orElse(null);
            }
            if (!contained) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasDeclarationConflict(BlockStmt elseBlock, NodeList<Statement> stmts,
            int fromIndex) {
        if (fromIndex >= stmts.size()) {
            return false;
        }
        Set<String> elseVars = collectTopLevelDeclaredVars(elseBlock);
        Set<String> elseLabels = collectDeclaredLabels(elseBlock);
        if (elseVars.isEmpty() && elseLabels.isEmpty()) {
            return false;
        }
        for (int k = fromIndex; k < stmts.size(); k++) {
            Statement following = stmts.get(k);
            for (VariableDeclarator vd : following.findAll(VariableDeclarator.class)) {
                if (elseVars.contains(vd.getNameAsString())) {
                    return true;
                }
            }
            for (LabeledStmt lbl : following.findAll(LabeledStmt.class)) {
                if (elseLabels.contains(lbl.getLabel().asString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Set<String> collectTopLevelDeclaredVars(BlockStmt block) {
        Set<String> names = new LinkedHashSet<>();
        for (Statement stmt : block.getStatements()) {
            if (stmt instanceof ExpressionStmt es
                    && es.getExpression() instanceof VariableDeclarationExpr decl) {
                for (VariableDeclarator vd : decl.getVariables()) {
                    names.add(vd.getNameAsString());
                }
            }
        }
        return names;
    }

    private static Set<String> collectDeclaredLabels(BlockStmt block) {
        Set<String> labels = new LinkedHashSet<>();
        for (LabeledStmt lbl : block.findAll(LabeledStmt.class)) {
            labels.add(lbl.getLabel().asString());
        }
        return labels;
    }

    private static Optional<Set<Integer>> collectChainValues(IfStmt head, Expression selector,
            Set<Integer> alreadySeen) {
        Set<Integer> collected = new HashSet<>();
        IfStmt cursor = head;
        while (cursor != null) {
            Optional<EqualityMatch> match = matchEqualityCondition(cursor.getCondition());
            if (match.isEmpty() || !selector.equals(match.get().selector())) {
                return Optional.empty();
            }
            for (int v : match.get().values()) {
                if (alreadySeen.contains(v) || !collected.add(v)) {
                    return Optional.empty();
                }
            }
            Optional<Statement> elseOpt = cursor.getElseStmt();
            if (elseOpt.isEmpty()) {
                cursor = null;
            } else if (elseOpt.get() instanceof IfStmt next) {
                cursor = next;
            } else {
                cursor = null;
            }
        }
        return Optional.of(collected);
    }

    private static boolean isElseOfSameSelector(BlockStmt block, Expression selector) {
        Optional<Node> parent = block.getParentNode();
        if (parent.isEmpty() || !(parent.get() instanceof IfStmt parentIf)) {
            return false;
        }
        if (parentIf.getElseStmt().isEmpty()
                || !sameInstance(parentIf.getElseStmt().get(), block)) {
            return false;
        }
        Optional<EqualityMatch> match = matchEqualityCondition(parentIf.getCondition());
        return match.isPresent() && selector.equals(match.get().selector());
    }

    private static boolean isElseBranchOfIf(IfStmt stmt) {
        Optional<Node> parent = stmt.getParentNode();
        return parent.isPresent() && parent.get() instanceof IfStmt parentIf
                && parentIf.getElseStmt().isPresent()
                && sameInstance(parentIf.getElseStmt().get(), stmt);
    }

    private static boolean disjoint(Set<Integer> a, List<Integer> b) {
        for (int v : b) {
            if (a.contains(v)) {
                return false;
            }
        }
        return true;
    }

    private static BlockStmt asBlock(Statement stmt) {
        if (stmt instanceof BlockStmt block) {
            return block;
        }
        BlockStmt block = new BlockStmt();
        block.addStatement(stmt);
        return block;
    }

    private static Statement unwrapSingleIfBlock(Statement stmt) {
        if (stmt instanceof BlockStmt block && block.getStatements().size() == 1
                && block.getStatement(0) instanceof IfStmt innerIf) {
            return innerIf;
        }
        return stmt;
    }

    private static ReturnStmt extractSingleReturn(Statement stmt) {
        if (stmt instanceof ReturnStmt ret) {
            return ret;
        }
        if (stmt instanceof BlockStmt block && block.getStatements().size() == 1
                && block.getStatement(0) instanceof ReturnStmt ret) {
            return ret;
        }
        return null;
    }

    private static Expression unwrapParens(Expression expr) {
        Expression cursor = expr;
        while (cursor instanceof EnclosedExpr enclosed) {
            cursor = enclosed.getInner();
        }
        return cursor;
    }

    private static boolean isAttached(Node node, Node root) {
        Node cursor = node;
        while (cursor != null) {
            if (sameInstance(cursor, root)) {
                return true;
            }
            cursor = cursor.getParentNode().orElse(null);
        }
        return false;
    }

    private static boolean isAncestorOrSame(Node ancestor, Node descendant) {
        Node cursor = descendant;
        while (cursor != null) {
            if (sameInstance(cursor, ancestor)) {
                return true;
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

    private record EqualityMatch(Expression selector, List<Integer> values,
            List<Expression> labelExprs) {
    }

    private record CaseBranch(List<Expression> labelExprs, BlockStmt body) {
    }
}
