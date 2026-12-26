import { isDocBlockComment } from "./doc-targets.mjs";
import { collectBypassedLines } from "./lint-bypass.mjs";

const FORBIDDEN_IO_MODULES = new Set(["node:net", "node:http", "node:https", "ws", "capnweb"]);

const LAYER_RULES = [
  {
    name: "@open592/protocol",
    pathFragment: "/packages/protocol/src/",
    allowedWorkspace: new Set(["@open592/logging"]),
    forbidIo: true,
    forbiddenPackages: new Set(),
  },
  {
    name: "@open592/engine",
    pathFragment: "/packages/engine/src/",
    allowedWorkspace: new Set(["@open592/protocol", "@open592/logging"]),
    forbidIo: true,
    forbiddenPackages: new Set(),
  },
  {
    name: "@open592/content",
    pathFragment: "/packages/content/src/",
    allowedWorkspace: new Set(["@open592/engine", "@open592/protocol", "@open592/logging"]),
    forbidIo: true,
    forbiddenPackages: new Set(),
  },
  {
    name: "@open592/world",
    pathFragment: "/services/world/src/",
    allowedWorkspace: null,
    forbidIo: false,
    forbiddenPackages: new Set(["@open592/storage", "ws", "capnweb"]),
  },
];

/** Evaluates whether {@code specifier} violates workspace dependency direction for {@code normalizedPath}. */
export function checkLayerBoundaryImport(normalizedPath, specifier) {
  for (const rule of LAYER_RULES) {
    if (!normalizedPath.includes(rule.pathFragment)) {
      continue;
    }
    if (rule.forbidIo && FORBIDDEN_IO_MODULES.has(specifier)) {
      return `${rule.name} must remain pure and transport-free; cannot import '${specifier}'.`;
    }
    if (
      rule.allowedWorkspace !== null &&
      specifier.startsWith("@open592/") &&
      !rule.allowedWorkspace.has(specifier)
    ) {
      return `${rule.name} cannot depend on '${specifier}'; allowed workspace imports: ${[...rule.allowedWorkspace].join(", ")}.`;
    }
    if (rule.forbiddenPackages.has(specifier)) {
      return `${rule.name} cannot import '${specifier}' directly; respect Coordinator/RPC encapsulation boundaries.`;
    }
  }
  return null;
}

/** Oxlint rule enforcing one-way workspace dependency boundaries across protocol, engine, content, and services. */
export const layerBoundariesRule = {
  meta: {
    type: "problem",
    docs: {
      description:
        "Enforce one-way workspace dependency boundaries across protocol, engine, content, and services.",
    },
    schema: [],
  },
  create(context) {
    const normalizedPath = context.filename.replaceAll("\\", "/");
    const bypassedLines = collectBypassedLines(
      context.sourceCode,
      "layer-boundaries",
      isDocBlockComment,
    );
    return {
      ImportDeclaration(node) {
        if (!node.source || typeof node.source.value !== "string") {
          return;
        }
        if (node.loc && bypassedLines.has(node.loc.start.line)) {
          return;
        }
        const violation = checkLayerBoundaryImport(normalizedPath, node.source.value);
        if (violation !== null) {
          context.report({ node, message: violation });
        }
      },
    };
  },
};
