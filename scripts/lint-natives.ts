import { readFileSync } from "node:fs";
import { glob } from "node:fs/promises";
import path from "node:path";

import { resolveRepoRoot } from "./lib/proc.ts";

const PLATFORM_IFDEF_PATTERN =
  /^\s*#\s*(if|ifdef|ifndef|elif)\b[^\n]*\b(_WIN32|_WIN64|__APPLE__|__MACH__|__linux__|__unix__|WIN32)\b/u;

/** Violation reported by the native C++ policy linter. */
export interface NativePolicyViolation {
  /** Repository-relative path of the offending file. */
  readonly file: string;
  /** One-based line number of the violation. */
  readonly line: number;
  /** Human-readable explanation of the rule violation. */
  readonly message: string;
}

function isPublicHeaderFile(filePath: string): boolean {
  return filePath.includes("/include/") && filePath.endsWith(".hpp");
}

function nextNonBlankLine(lines: readonly string[], startIndex: number): string {
  for (let index = startIndex; index < lines.length; index += 1) {
    const candidate = lines[index]?.trim() ?? "";
    if (candidate.length > 0) {
      return candidate;
    }
  }
  return "";
}

function isPublicHeaderDeclaration(line: string): boolean {
  if (line.length === 0) {
    return false;
  }
  if (line.startsWith("#") || line.startsWith("}") || line.startsWith("private:")) {
    return false;
  }
  return true;
}

/** Scans a single native source file for C++-only, doc-comment-only, and zero-ifdef rules. */
export function scanNativeSource(
  relativeFile: string,
  source: string,
): readonly NativePolicyViolation[] {
  const violations: NativePolicyViolation[] = [];

  if (/\.(c|h)$/iu.test(relativeFile)) {
    violations.push({
      file: relativeFile,
      line: 1,
      message:
        "C sources and .h headers are forbidden under natives/; use modern C++23 (.hpp/.cpp).",
    });
  }

  if (relativeFile.endsWith(".mm") && !relativeFile.includes("/src/platform/macos/")) {
    violations.push({
      file: relativeFile,
      line: 1,
      message: "Objective-C++ (.mm) files are permitted only under src/platform/macos/.",
    });
  }

  const lines = source.split("\n");
  for (let lineIndex = 0; lineIndex < lines.length; lineIndex += 1) {
    const rawLine = lines[lineIndex] ?? "";
    if (PLATFORM_IFDEF_PATTERN.test(rawLine)) {
      violations.push({
        file: relativeFile,
        line: lineIndex + 1,
        message:
          "Platform #ifdef directives are forbidden; split OS code into src/platform/{win32,linux,macos}/.",
      });
    }
  }

  let line = 1;
  let index = 0;

  while (index < source.length) {
    const ch = source[index];
    const next = source[index + 1];

    if (ch === "\n") {
      line += 1;
      index += 1;
      continue;
    }

    if (ch === '"' || ch === "'") {
      const quote = ch;
      index += 1;
      while (index < source.length) {
        const inner = source[index];
        if (inner === "\\") {
          index += 2;
          continue;
        }
        if (inner === "\n") {
          line += 1;
        }
        index += 1;
        if (inner === quote) {
          break;
        }
      }
      continue;
    }

    if (ch === "/" && next === "/") {
      violations.push({
        file: relativeFile,
        line,
        message: "Inline // comments are forbidden; use Doxygen /** */ on public headers only.",
      });
      while (index < source.length && source[index] !== "\n") {
        index += 1;
      }
      continue;
    }

    if (ch === "/" && next === "*") {
      const startLine = line;
      const isDoxygen =
        source[index + 2] === "*" && source[index + 3] !== "*" && source[index + 3] !== "/";
      index += 2;
      while (index < source.length && !(source[index] === "*" && source[index + 1] === "/")) {
        if (source[index] === "\n") {
          line += 1;
        }
        index += 1;
      }
      const endLine = line;
      index += 2;

      if (!isDoxygen) {
        violations.push({
          file: relativeFile,
          line: startLine,
          message: "Non-documentation block comments are forbidden.",
        });
        continue;
      }

      if (!isPublicHeaderFile(relativeFile)) {
        violations.push({
          file: relativeFile,
          line: startLine,
          message:
            "Doxygen comments are permitted only on public API declarations under include/**/*.hpp.",
        });
        continue;
      }

      const following = nextNonBlankLine(lines, endLine);
      if (!isPublicHeaderDeclaration(following)) {
        violations.push({
          file: relativeFile,
          line: startLine,
          message: "Doxygen comments must immediately precede a public declaration.",
        });
      }
      continue;
    }

    index += 1;
  }

  return violations;
}

/** Verifies all native files under natives/ adhere to C++23, platform-split, and comment policies. */
export async function lintNativeSources(): Promise<void> {
  const repoRoot = resolveRepoRoot();
  const violations: NativePolicyViolation[] = [];

  for await (const relativeFile of glob("natives/**/*.{c,cc,cpp,h,hpp,m,mm}", { cwd: repoRoot })) {
    const normalized = relativeFile.replaceAll("\\", "/");
    if (normalized.includes("/build/") || normalized.startsWith("natives/build/")) {
      continue;
    }
    const content = readFileSync(path.join(repoRoot, relativeFile), "utf8");
    violations.push(...scanNativeSource(normalized, content));
  }

  if (violations.length > 0) {
    for (const violation of violations) {
      console.error(`${violation.file}:${violation.line}: ${violation.message}`);
    }
    throw new Error(`Found ${violations.length} native policy violation(s).`);
  }
}

if (import.meta.main) {
  await lintNativeSources();
}
