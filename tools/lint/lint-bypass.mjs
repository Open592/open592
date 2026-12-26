const SUPPRESSION_PATTERN =
  /\b(oxlint-disable|eslint-disable|@ts-ignore|@ts-expect-error|@ts-nocheck)\b/iu;
const BYPASS_PREFIX_PATTERN = /^open592-lint-ignore\b/iu;
const BYPASS_DIRECTIVE_PATTERN = /^open592-lint-ignore\(\s*([a-z][a-z0-9-]*)\s*\)\s*:\s*(.+)$/u;
const ALLOWED_TS_BYPASS_RULES = new Set([
  "doc-comments-only",
  "require-public-jsdoc",
  "no-ts-accessibility",
  "no-timers-in-engine",
  "import-order",
  "layer-boundaries",
]);
const MIN_BYPASS_REASON_LENGTH = 10;

function normalizeCommentBody(rawBody) {
  return rawBody
    .split("\n")
    .map((lineText) => lineText.trim().replace(/^\*\s?/u, ""))
    .join(" ")
    .replaceAll(/\s+/gu, " ")
    .trim();
}

/** Returns whether a comment contains a forbidden third-party TypeScript/linter suppression. */
export function containsThirdPartySuppression(rawBody) {
  return SUPPRESSION_PATTERN.test(rawBody);
}

/** Parses and validates an {@code open592-lint-ignore(<rule>): <reason>} comment directive. */
export function parseBypassDirective(rawBody) {
  const normalized = normalizeCommentBody(rawBody);
  if (!BYPASS_PREFIX_PATTERN.test(normalized)) {
    return { kind: "none" };
  }
  const match = BYPASS_DIRECTIVE_PATTERN.exec(normalized);
  if (match === null) {
    return {
      kind: "invalid",
      message:
        "Invalid lint bypass directive; use 'open592-lint-ignore(<rule>): <reason>' with a descriptive reason.",
    };
  }
  const rule = match[1];
  const reason = match[2].trim();
  if (!ALLOWED_TS_BYPASS_RULES.has(rule)) {
    return {
      kind: "invalid",
      message: `Unknown open592 lint bypass rule '${rule}'; allowed rules: doc-comments-only, require-public-jsdoc, no-ts-accessibility, no-timers-in-engine.`,
    };
  }
  if (reason.length < MIN_BYPASS_REASON_LENGTH) {
    return {
      kind: "invalid",
      message: `Lint bypass for '${rule}' requires a descriptive reason of at least ${MIN_BYPASS_REASON_LENGTH} characters.`,
    };
  }
  return { kind: "valid", rule };
}

/** Collects line numbers explicitly bypassed for {@code targetRule} via reasoned directives. */
export function collectBypassedLines(sourceCode, targetRule, isDocBlockComment) {
  const bypassedLines = new Set();
  for (const comment of sourceCode.getAllComments()) {
    if (comment.type === "Shebang" || isDocBlockComment(comment)) {
      continue;
    }
    if (containsThirdPartySuppression(comment.value)) {
      continue;
    }
    const bypass = parseBypassDirective(comment.value);
    if (bypass.kind === "valid" && bypass.rule === targetRule && comment.loc) {
      bypassedLines.add(comment.loc.end.line);
      bypassedLines.add(comment.loc.end.line + 1);
    }
  }
  return bypassedLines;
}
