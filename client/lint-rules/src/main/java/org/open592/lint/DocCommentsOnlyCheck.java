package org.open592.lint;

import com.puppycrawl.tools.checkstyle.api.AbstractCheck;
import com.puppycrawl.tools.checkstyle.api.DetailAST;
import com.puppycrawl.tools.checkstyle.api.TokenTypes;
import java.util.Locale;
import java.util.Set;

/** Checkstyle rule permitting only Javadoc comments on public or protected API declarations. */
public final class DocCommentsOnlyCheck extends AbstractCheck {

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

    /** Inspects every comment token and reports non-Javadoc or non-public comments. */
    @Override
    public void visitToken(DetailAST ast) {
        if (ast.getType() == TokenTypes.SINGLE_LINE_COMMENT) {
            log(ast, "Inline // comments are forbidden. Use Javadoc on public APIs and move details to docs/.");
            return;
        }

        DetailAST contentNode = ast.getFirstChild();
        String content = contentNode != null ? contentNode.getText() : "";
        String lower = content.toLowerCase(Locale.ROOT);
        if (lower.contains("checkstyle:off") || lower.contains("nopmd")) {
            log(ast, "Inline linter suppression comments are forbidden.");
            return;
        }

        boolean isJavadoc = content.startsWith("*") && !content.startsWith("**");
        if (!isJavadoc) {
            log(ast, "Non-documentation block comments are forbidden. Use Javadoc on public APIs only.");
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
