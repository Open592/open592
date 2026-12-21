import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";

import { afterEach, describe, expect, it } from "vitest";

import { resolveRepoRoot, runCommand } from "./lib/proc.ts";

const tempDirs: string[] = [];

function lintSnippet(fileName: string, content: string): { status: number; output: string } {
  const dir = mkdtempSync(path.join(os.tmpdir(), "open592-oxlint-"));
  tempDirs.push(dir);
  const filePath = path.join(dir, fileName);
  writeFileSync(filePath, content, "utf8");
  const repoRoot = resolveRepoRoot();
  const result = runCommand(
    "pnpm",
    ["exec", "oxlint", "-c", path.join(repoRoot, ".oxlintrc.json"), "--deny-warnings", filePath],
    { cwd: repoRoot, capture: true, allowFailure: true },
  );
  return {
    status: result.status,
    output: `${result.stdout}\n${result.stderr}`,
  };
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop();
    if (dir !== undefined) {
      rmSync(dir, { force: true, recursive: true });
    }
  }
});

describe("open592 custom Oxlint rules", () => {
  it("allows JSDoc on exported APIs with zero other comments", () => {
    const result = lintSnippet(
      "valid.ts",
      "/** Computes a doubled value. */\nexport function doubleValue(n: number): number {\n  return n * 2;\n}\n",
    );
    expect(result.status).toBe(0);
  });

  it("rejects inline comments", () => {
    const result = lintSnippet(
      "inline.ts",
      "/** Computes a value. */\nexport function value(): number {\n  // forbidden\n  return 1;\n}\n",
    );
    expect(result.status).not.toBe(0);
    expect(result.output).toContain("open592(doc-comments-only)");
  });

  it("rejects missing JSDoc on exported APIs", () => {
    const result = lintSnippet(
      "missing-doc.ts",
      "export function undocumented(): number {\n  return 1;\n}\n",
    );
    expect(result.status).not.toBe(0);
    expect(result.output).toContain("open592(require-public-jsdoc)");
  });

  it("rejects JSDoc attached to non-exported helpers", () => {
    const result = lintSnippet(
      "private-doc.ts",
      "/** Not exported. */\nfunction internal(): number {\n  return 1;\n}\n\n/** Public API. */\nexport function run(): number {\n  return internal();\n}\n",
    );
    expect(result.status).not.toBe(0);
    expect(result.output).toContain("open592(doc-comments-only)");
  });

  it("rejects TypeScript private and public modifiers in favor of native #private", () => {
    const result = lintSnippet(
      "ts-access.ts",
      "/** Counter example. */\nexport class Counter {\n  private value = 0;\n\n  /** Reads count. */\n  public read(): number {\n    return this.value;\n  }\n}\n",
    );
    expect(result.status).not.toBe(0);
    expect(result.output).toContain("open592(no-ts-accessibility)");
  });
});
