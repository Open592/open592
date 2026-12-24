const THIRD_PARTY_SUPPRESSION_PATTERN =
  /\b(NOLINT|NOLINTNEXTLINE|NOLINTBEGIN|NOLINTEND|oxlint-disable|eslint-disable|checkstyle:off|nopmd)\b/iu;
const BYPASS_PREFIX_PATTERN = /^open592-lint-ignore\b/iu;
const BYPASS_DIRECTIVE_PATTERN = /^open592-lint-ignore\(\s*([a-z][a-z0-9-]*)\s*\)\s*:\s*(.+)$/u;
const MIN_BYPASS_REASON_LENGTH = 10;

/** Parsed outcome of an inline or block open592 lint bypass directive. */
export interface BypassDirectiveResult {
  /** Whether the comment contained no directive, a valid directive, or an invalid directive. */
  readonly kind: "none" | "valid" | "invalid";
  /** Target rule name when {@link kind} is {@code "valid"}. */
  readonly rule?: string;
  /** Validation error message when {@link kind} is {@code "invalid"}. */
  readonly message?: string;
}

function normalizeCommentBody(rawBody: string): string {
  return rawBody
    .split("\n")
    .map((lineText) => lineText.trim().replace(/^\*\s?/u, ""))
    .join(" ")
    .replaceAll(/\s+/gu, " ")
    .trim();
}

/** Returns whether a comment body contains a forbidden third-party linter suppression marker. */
export function containsThirdPartySuppression(rawBody: string): boolean {
  return THIRD_PARTY_SUPPRESSION_PATTERN.test(rawBody);
}

/** Parses and validates an {@code open592-lint-ignore(<rule>): <reason>} directive. */
export function parseBypassDirective(
  rawBody: string,
  allowedRules: ReadonlySet<string>,
  scopeLabel: string,
): BypassDirectiveResult {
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
  const rule = match[1] ?? "";
  const reason = (match[2] ?? "").trim();
  if (!allowedRules.has(rule)) {
    const allowedList = [...allowedRules].join(", ");
    return {
      kind: "invalid",
      message: `Unknown ${scopeLabel} lint bypass rule '${rule}'; allowed rules: ${allowedList}.`,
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
