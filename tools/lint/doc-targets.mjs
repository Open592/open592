/** Returns whether an ESTree comment node is a JSDoc block comment ({@code /** ... *\/}). */
export function isDocBlockComment(comment) {
  return (
    comment.type === "Block" && comment.value.startsWith("*") && !comment.value.startsWith("**")
  );
}

/** Returns whether an AST node is an exported declaration. */
export function isExportedDeclaration(node) {
  return node.type === "ExportNamedDeclaration" || node.type === "ExportDefaultDeclaration";
}

/** Returns whether an export AST node is a re-export without an inline declaration. */
export function isReExport(node) {
  return (
    node.type === "ExportAllDeclaration" ||
    (node.type === "ExportNamedDeclaration" &&
      (node.declaration === null || node.declaration === undefined))
  );
}

/** Returns whether a class member AST node is public (neither TS private nor JS #private). */
export function isPublicClassMember(node) {
  if (
    node.type !== "MethodDefinition" &&
    node.type !== "PropertyDefinition" &&
    node.type !== "AccessorProperty"
  ) {
    return false;
  }
  return node.accessibility !== "private" && (!node.key || node.key.type !== "PrivateIdentifier");
}

function isInterfaceOrTypeMember(node) {
  return (
    node.type === "TSPropertySignature" ||
    node.type === "TSMethodSignature" ||
    node.type === "TSIndexSignature" ||
    node.type === "TSCallSignatureDeclaration" ||
    node.type === "TSConstructSignatureDeclaration"
  );
}

/** Returns whether an AST node is nested inside an exported declaration of one of {@code types}. */
export function hasParentExported(node, types) {
  let current = node.parent;
  while (current) {
    if (types.includes(current.type)) {
      return Boolean(current.parent && isExportedDeclaration(current.parent));
    }
    current = current.parent;
  }
  return false;
}

/** Collects line numbers where public/exported JSDoc comments are permitted in {@code ast}. */
export function collectAllowedDocTargets(ast) {
  const targetStartLines = new Set();
  const classTypes = ["ClassDeclaration", "ClassExpression"];
  const typeDeclTypes = ["TSInterfaceDeclaration", "TSTypeAliasDeclaration"];

  function visit(node, parent) {
    if (!node || typeof node !== "object") {
      return;
    }
    node.parent = parent;
    if (node.loc) {
      if (isExportedDeclaration(node) && !isReExport(node)) {
        targetStartLines.add(node.loc.start.line);
      } else if (isPublicClassMember(node) && hasParentExported(node, classTypes)) {
        targetStartLines.add(node.loc.start.line);
      } else if (isInterfaceOrTypeMember(node) && hasParentExported(node, typeDeclTypes)) {
        targetStartLines.add(node.loc.start.line);
      }
    }

    for (const key of Object.keys(node)) {
      if (key === "parent" || key === "loc" || key === "range") {
        continue;
      }
      const value = node[key];
      if (Array.isArray(value)) {
        for (const item of value) {
          if (item && typeof item.type === "string") {
            visit(item, node);
          }
        }
      } else if (value && typeof value.type === "string") {
        visit(value, node);
      }
    }
  }

  visit(ast, null);
  return targetStartLines;
}

/** Returns the JSDoc block comment immediately preceding {@code node}, or {@code null}. */
export function findImmediateDocComment(sourceCode, node) {
  const comments = sourceCode.getCommentsBefore(node);
  const last = comments.at(-1);
  if (!last || !isDocBlockComment(last) || !last.loc || !node.loc) {
    return null;
  }
  const lineGap = node.loc.start.line - last.loc.end.line;
  return lineGap >= 0 && lineGap <= 1 ? last : null;
}
