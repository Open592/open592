import { readFileSync } from "node:fs";
import { glob } from "node:fs/promises";
import path from "node:path";

import { resolveRepoRoot } from "./lib/proc.ts";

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
      if (trimmed.startsWith("#")) {
        violations.push({
          file: normalized,
          line: index + 1,
          message: "Comments are forbidden in CMake files; document native builds in docs/.",
        });
      }
    }
  }
  return violations;
}

/** Verifies cross-repository conventions including justfile docs, CMake hygiene, and LF endings. */
export async function lintRepositoryPolicies(): Promise<void> {
  const repoRoot = resolveRepoRoot();
  const violations: RepoPolicyViolation[] = [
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
