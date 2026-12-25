import {
  collectAllowedDocTargets,
  findImmediateDocComment,
  hasParentExported,
  isDocBlockComment,
  isPublicClassMember,
  isReExport,
} from "./doc-targets.mjs";
import {
  collectBypassedLines,
  containsThirdPartySuppression,
  parseBypassDirective,
} from "./lint-bypass.mjs";

const EXPORTED_CLASS_TYPES = ["ClassDeclaration", "ClassExpression"];

function classifyImportGroup(specifier) {
  if (specifier.startsWith(".")) {
    return 2;
  }
  if (specifier.startsWith("@open592/")) {
    return 1;
  }
  return 0;
}

function groupLabel(group) {
  if (group === 0) {
    return "external";
  }
  if (group === 1) {
    return "@open592/ project";
  }
  return "local";
}

function reportNonDocComment(context, comment, fallbackMessage) {
  const bypass = parseBypassDirective(comment.value);
  if (bypass.kind === "valid") {
    return;
  }
  context.report({
    loc: comment.loc,
    message: bypass.kind === "invalid" ? bypass.message : fallbackMessage,
  });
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
            const bypassedDocLines = collectBypassedLines(
              sourceCode,
              "doc-comments-only",
              isDocBlockComment,
            );
            for (const comment of sourceCode.getAllComments()) {
              if (comment.type === "Shebang") {
                continue;
              }
              if (containsThirdPartySuppression(comment.value)) {
                context.report({
                  loc: comment.loc,
                  message: "Inline linter or compiler suppression comments are forbidden.",
                });
                continue;
              }
              if (comment.type === "Line") {
                reportNonDocComment(
                  context,
                  comment,
                  "Inline comments are forbidden. Document public APIs with JSDoc or use 'open592-lint-ignore(doc-comments-only): <reason>'.",
                );
                continue;
              }
              if (!isDocBlockComment(comment)) {
                reportNonDocComment(
                  context,
                  comment,
                  "Non-documentation block comments are forbidden. Use JSDoc on public APIs or 'open592-lint-ignore(doc-comments-only): <reason>'.",
                );
                continue;
              }
              if (comment.loc && bypassedDocLines.has(comment.loc.start.line)) {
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
        const bypassedLines = collectBypassedLines(
          sourceCode,
          "require-public-jsdoc",
          isDocBlockComment,
        );
        function checkNode(node) {
          if (node.loc && bypassedLines.has(node.loc.start.line)) {
            return;
          }
          if (findImmediateDocComment(sourceCode, node) === null) {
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
            if (isPublicClassMember(node) && hasParentExported(node, EXPORTED_CLASS_TYPES)) {
              checkNode(node);
            }
          },
          PropertyDefinition(node) {
            if (isPublicClassMember(node) && hasParentExported(node, EXPORTED_CLASS_TYPES)) {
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
        const bypassedLines = collectBypassedLines(
          context.sourceCode,
          "no-ts-accessibility",
          isDocBlockComment,
        );
        function checkMember(node) {
          if (node.loc && bypassedLines.has(node.loc.start.line)) {
            return;
          }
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
        if (
          !normalizedPath.includes("/packages/protocol/src/") &&
          !normalizedPath.includes("/services/world/src/engine/") &&
          !normalizedPath.includes("/server/src/engine/")
        ) {
          return {};
        }
        const bypassedLines = collectBypassedLines(
          context.sourceCode,
          "no-timers-in-engine",
          isDocBlockComment,
        );
        return {
          CallExpression(node) {
            if (node.loc && bypassedLines.has(node.loc.start.line)) {
              return;
            }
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
    "import-order": {
      meta: {
        type: "layout",
        docs: {
          description:
            "Enforce import grouping: external dependencies, @open592/ project dependencies, then local relative dependencies.",
        },
        schema: [],
      },
      create(context) {
        const sourceCode = context.sourceCode;
        const bypassedLines = collectBypassedLines(sourceCode, "import-order", isDocBlockComment);

        return {
          Program(programNode) {
            const imports = programNode.body.filter(
              (node) =>
                node.type === "ImportDeclaration" &&
                Array.isArray(node.specifiers) &&
                node.specifiers.length > 0 &&
                node.source &&
                typeof node.source.value === "string",
            );
            let prevGroup = -1;
            let prevEndLine = -1;
            for (const node of imports) {
              if (node.loc && bypassedLines.has(node.loc.start.line)) {
                prevGroup = -1;
                prevEndLine = -1;
                continue;
              }
              const group = classifyImportGroup(node.source.value);
              if (prevGroup !== -1) {
                if (group < prevGroup) {
                  context.report({
                    node,
                    message: `Import '${node.source.value}' (${groupLabel(group)}) must appear before ${groupLabel(prevGroup)} imports. Expected order: external, @open592/ project, local.`,
                  });
                } else if (group > prevGroup && node.loc && prevEndLine !== -1) {
                  const blankLines = node.loc.start.line - prevEndLine - 1;
                  if (blankLines < 1) {
                    context.report({
                      node,
                      message: `Insert a blank line between ${groupLabel(prevGroup)} imports and ${groupLabel(group)} imports.`,
                    });
                  }
                }
              }
              prevGroup = group;
              prevEndLine = node.loc ? node.loc.end.line : -1;
            }
          },
        };
      },
    },
  },
};
