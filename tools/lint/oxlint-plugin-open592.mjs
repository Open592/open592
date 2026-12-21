const SUPPRESSION_PATTERN =
  /\b(oxlint-disable|eslint-disable|@ts-ignore|@ts-expect-error|@ts-nocheck)\b/iu;

function isDocBlockComment(comment) {
  return (
    comment.type === "Block" && comment.value.startsWith("*") && !comment.value.startsWith("**")
  );
}

function isExportedDeclaration(node) {
  return node.type === "ExportNamedDeclaration" || node.type === "ExportDefaultDeclaration";
}

function isReExport(node) {
  return (
    node.type === "ExportAllDeclaration" ||
    (node.type === "ExportNamedDeclaration" &&
      (node.declaration === null || node.declaration === undefined))
  );
}

function isPublicClassMember(node) {
  if (
    node.type !== "MethodDefinition" &&
    node.type !== "PropertyDefinition" &&
    node.type !== "AccessorProperty"
  ) {
    return false;
  }
  if (node.accessibility === "private") {
    return false;
  }
  if (node.key && node.key.type === "PrivateIdentifier") {
    return false;
  }
  return true;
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

function hasParentExportedClass(node) {
  let current = node.parent;
  while (current) {
    if (current.type === "ClassDeclaration" || current.type === "ClassExpression") {
      return Boolean(current.parent && isExportedDeclaration(current.parent));
    }
    current = current.parent;
  }
  return false;
}

function hasParentExportedType(node) {
  let current = node.parent;
  while (current) {
    if (current.type === "TSInterfaceDeclaration" || current.type === "TSTypeAliasDeclaration") {
      return Boolean(current.parent && isExportedDeclaration(current.parent));
    }
    current = current.parent;
  }
  return false;
}

function collectAllowedDocTargets(ast) {
  const targetStartLines = new Set();

  function visit(node, parent) {
    if (!node || typeof node !== "object") {
      return;
    }
    node.parent = parent;
    if (isExportedDeclaration(node) && !isReExport(node) && node.loc) {
      targetStartLines.add(node.loc.start.line);
    } else if (isPublicClassMember(node) && hasParentExportedClass(node) && node.loc) {
      targetStartLines.add(node.loc.start.line);
    } else if (isInterfaceOrTypeMember(node) && hasParentExportedType(node) && node.loc) {
      targetStartLines.add(node.loc.start.line);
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

function findImmediateDocComment(sourceCode, node) {
  const comments = sourceCode.getCommentsBefore(node);
  if (comments.length === 0) {
    return null;
  }
  const last = comments.at(-1);
  if (!last || !isDocBlockComment(last)) {
    return null;
  }
  if (!last.loc || !node.loc) {
    return null;
  }
  const lineGap = node.loc.start.line - last.loc.end.line;
  return lineGap >= 0 && lineGap <= 1 ? last : null;
}

/** Custom Oxlint plugin enforcing Open592 comment, documentation, and engine rules. */
export default {
  meta: {
    name: "open592",
  },
  rules: {
    "doc-comments-only": {
      meta: {
        type: "problem",
        docs: {
          description: "Allow only JSDoc comments on exported or public API declarations.",
        },
        schema: [],
      },
      create(context) {
        const sourceCode = context.sourceCode;
        return {
          Program(programNode) {
            const allowedStartLines = collectAllowedDocTargets(programNode);
            for (const comment of sourceCode.getAllComments()) {
              if (comment.type === "Shebang") {
                continue;
              }
              if (SUPPRESSION_PATTERN.test(comment.value)) {
                context.report({
                  loc: comment.loc,
                  message: "Inline linter or compiler suppression comments are forbidden.",
                });
                continue;
              }
              if (comment.type === "Line") {
                context.report({
                  loc: comment.loc,
                  message:
                    "Inline comments are forbidden. Document public APIs with JSDoc and move explanations to docs/.",
                });
                continue;
              }
              if (!isDocBlockComment(comment)) {
                context.report({
                  loc: comment.loc,
                  message:
                    "Non-documentation block comments are forbidden. Use JSDoc on public APIs only.",
                });
                continue;
              }
              const endLine = comment.loc.end.line;
              if (!allowedStartLines.has(endLine) && !allowedStartLines.has(endLine + 1)) {
                context.report({
                  loc: comment.loc,
                  message:
                    "JSDoc comments are permitted only immediately above exported or public API declarations.",
                });
              }
            }
          },
        };
      },
    },
    "require-public-jsdoc": {
      meta: {
        type: "problem",
        docs: {
          description: "Require JSDoc comments on all exported and public API declarations.",
        },
        schema: [],
      },
      create(context) {
        const sourceCode = context.sourceCode;
        function checkNode(node) {
          const doc = findImmediateDocComment(sourceCode, node);
          if (doc === null) {
            context.report({
              node,
              message: "Public API declarations must have a JSDoc comment.",
            });
          }
        }
        return {
          ExportNamedDeclaration(node) {
            if (!isReExport(node)) {
              checkNode(node);
            }
          },
          ExportDefaultDeclaration(node) {
            checkNode(node);
          },
          MethodDefinition(node) {
            if (isPublicClassMember(node) && hasParentExportedClass(node)) {
              checkNode(node);
            }
          },
          PropertyDefinition(node) {
            if (isPublicClassMember(node) && hasParentExportedClass(node)) {
              checkNode(node);
            }
          },
        };
      },
    },
    "no-ts-accessibility": {
      meta: {
        type: "problem",
        docs: {
          description:
            "Prefer native JavaScript #private members and default-public members over TypeScript private/public modifiers.",
        },
        schema: [],
      },
      create(context) {
        function checkMember(node) {
          if (node.accessibility === "private") {
            context.report({
              node,
              message:
                "Use native JavaScript #private fields or methods instead of the TypeScript private modifier.",
            });
          } else if (node.accessibility === "public") {
            context.report({
              node,
              message:
                "Omit the TypeScript public modifier; standard JavaScript class members are public by default.",
            });
          }
        }
        return {
          MethodDefinition: checkMember,
          PropertyDefinition: checkMember,
          AccessorProperty: checkMember,
        };
      },
    },
    "no-timers-in-engine": {
      meta: {
        type: "problem",
        docs: {
          description: "Disallow wall-clock timers inside the deterministic game engine.",
        },
        schema: [],
      },
      create(context) {
        const normalizedPath = context.filename.replaceAll("\\", "/");
        if (!normalizedPath.includes("/server/src/engine/")) {
          return {};
        }
        return {
          CallExpression(node) {
            if (
              node.callee.type === "Identifier" &&
              (node.callee.name === "setTimeout" || node.callee.name === "setInterval")
            ) {
              context.report({
                node,
                message:
                  "Wall-clock timers are forbidden in server/src/engine; use the tick scheduler.",
              });
            }
          },
        };
      },
    },
  },
};
