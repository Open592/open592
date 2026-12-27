import { existsSync, readFileSync } from "node:fs";
import { glob } from "node:fs/promises";
import path from "node:path";

import { parseBypassDirective } from "./lib/lint-bypass.ts";
import { resolveRepoRoot } from "./lib/proc.ts";

const SEMVER_PATTERN = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?$/u;
const ALLOWED_CMAKE_BYPASS_RULES = new Set<string>(["cmake-comments"]);
const VERSIONED_PACKAGE_MANIFESTS = [
  "package.json",
  "packages/logging/package.json",
  "packages/protocol/package.json",
  "packages/engine/package.json",
  "packages/content/package.json",
  "packages/coordinator-api/package.json",
  "packages/storage/package.json",
  "services/assets/package.json",
  "services/coordinator/package.json",
  "services/world/package.json",
  "server/package.json",
] as const;

/** Violation reported by the repository policy linter. */
export interface RepoPolicyViolation {
  /** Repository-relative path of the offending file. */
  readonly file: string;
  /** One-based line number of the violation. */
  readonly line: number;
  /** Human-readable explanation of the violation. */
  readonly message: string;
}

function checkJustfile(repoRoot: string): readonly RepoPolicyViolation[] {
  const violations: RepoPolicyViolation[] = [];
  const content = readFileSync(path.join(repoRoot, "justfile"), "utf8");
  const lines = content.split("\n");

  for (let index = 0; index < lines.length; index += 1) {
    const raw = lines[index] ?? "";
    const trimmed = raw.trim();

    if (raw.endsWith("\r")) {
      violations.push({
        file: "justfile",
        line: index + 1,
        message: "CRLF line ending is forbidden in justfile.",
      });
    }

    if (trimmed.startsWith("#")) {
      const next = (lines[index + 1] ?? "").trim();
      const isRecipeHeader =
        !next.startsWith("set ") &&
        !next.includes(":=") &&
        /^[a-z][a-z0-9_-]*(\s+[^:]*)?:/u.test(next);
      if (!isRecipeHeader) {
        violations.push({
          file: "justfile",
          line: index + 1,
          message:
            "Only recipe documentation comments immediately above a recipe are permitted in justfile.",
        });
      }
      continue;
    }

    if (
      !trimmed.startsWith("set ") &&
      !trimmed.includes(":=") &&
      /^[a-z][a-z0-9_-]*(\s+[^:]*)?:/u.test(trimmed) &&
      !raw.startsWith(" ") &&
      !raw.startsWith("\t")
    ) {
      const prev = (lines[index - 1] ?? "").trim();
      if (!prev.startsWith("#")) {
        violations.push({
          file: "justfile",
          line: index + 1,
          message: "Every justfile recipe must have a leading documentation comment.",
        });
      }
    }
  }

  return violations;
}

async function checkDocs(repoRoot: string): Promise<readonly RepoPolicyViolation[]> {
  const violations: RepoPolicyViolation[] = [];
  for await (const relativeFile of glob("docs/**/*.md", { cwd: repoRoot })) {
    const normalized = relativeFile.replaceAll("\\", "/");
    const content = readFileSync(path.join(repoRoot, relativeFile), "utf8");
    const lines = content.split("\n");
    for (let index = 0; index < lines.length; index += 1) {
      const line = lines[index] ?? "";
      if (line.includes("<!--")) {
        violations.push({
          file: normalized,
          line: index + 1,
          message: "HTML comments are forbidden in Markdown documentation files.",
        });
      }
      if (line.endsWith("\r")) {
        violations.push({
          file: normalized,
          line: index + 1,
          message: "CRLF line ending is forbidden in Markdown documentation files.",
        });
      }
    }
  }
  return violations;
}

function checkCmakeCommentLine(
  normalized: string,
  lineNumber: number,
  trimmed: string,
): RepoPolicyViolation | null {
  const bypass = parseBypassDirective(trimmed.slice(1).trim(), ALLOWED_CMAKE_BYPASS_RULES, "CMake");
  if (bypass.kind === "valid") {
    return null;
  }
  return {
    file: normalized,
    line: lineNumber,
    message:
      bypass.kind === "invalid"
        ? (bypass.message ?? "Invalid CMake lint bypass directive.")
        : "Comments are forbidden in CMake files; document native builds in docs/ or use '# open592-lint-ignore(cmake-comments): <reason>'.",
  };
}

async function checkCmakeFiles(repoRoot: string): Promise<readonly RepoPolicyViolation[]> {
  const violations: RepoPolicyViolation[] = [];
  for await (const relativeFile of glob("natives/**/{CMakeLists.txt,*.cmake}", { cwd: repoRoot })) {
    const normalized = relativeFile.replaceAll("\\", "/");
    if (normalized.includes("/build/")) {
      continue;
    }
    const content = readFileSync(path.join(repoRoot, relativeFile), "utf8");
    const lines = content.split("\n");
    for (let index = 0; index < lines.length; index += 1) {
      const trimmed = (lines[index] ?? "").trim();
      if (!trimmed.startsWith("#")) {
        continue;
      }
      const violation = checkCmakeCommentLine(normalized, index + 1, trimmed);
      if (violation !== null) {
        violations.push(violation);
      }
    }
  }
  return violations;
}

function checkVersionSync(repoRoot: string): readonly RepoPolicyViolation[] {
  const violations: RepoPolicyViolation[] = [];
  const versionPath = path.join(repoRoot, "VERSION");
  if (!existsSync(versionPath)) {
    violations.push({
      file: "VERSION",
      line: 1,
      message: "Root VERSION file is required as the single source of truth for project version.",
    });
    return violations;
  }
  const rawVersion = readFileSync(versionPath, "utf8");
  if (rawVersion.includes("\r")) {
    violations.push({
      file: "VERSION",
      line: 1,
      message: "CRLF line ending is forbidden in VERSION.",
    });
  }
  const version = rawVersion.trim();
  if (!SEMVER_PATTERN.test(version)) {
    violations.push({
      file: "VERSION",
      line: 1,
      message: `VERSION must be a valid semantic version (found '${version}').`,
    });
    return violations;
  }

  for (const manifestRel of VERSIONED_PACKAGE_MANIFESTS) {
    const manifestPath = path.join(repoRoot, manifestRel);
    if (!existsSync(manifestPath)) {
      continue;
    }
    const parsed: unknown = JSON.parse(readFileSync(manifestPath, "utf8"));
    const pkgVersion: unknown =
      typeof parsed === "object" && parsed !== null ? Reflect.get(parsed, "version") : undefined;
    if (pkgVersion !== version) {
      violations.push({
        file: manifestRel,
        line: 1,
        message: `Package version '${String(pkgVersion)}' must match root VERSION '${version}'.`,
      });
    }
  }

  return violations;
}

/** Verifies cross-repository conventions including justfile docs, CMake hygiene, and LF endings. */
export async function lintRepositoryPolicies(): Promise<void> {
  const repoRoot = resolveRepoRoot();
  const violations: RepoPolicyViolation[] = [
    ...checkVersionSync(repoRoot),
    ...checkJustfile(repoRoot),
    ...(await checkDocs(repoRoot)),
    ...(await checkCmakeFiles(repoRoot)),
  ];

  if (violations.length > 0) {
    for (const violation of violations) {
      console.error(`${violation.file}:${violation.line}: ${violation.message}`);
    }
    throw new Error(`Found ${violations.length} repository policy violation(s).`);
  }
}

if (import.meta.main) {
  await lintRepositoryPolicies();
}
