import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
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

  it("allows reasoned open592-lint-ignore bypasses for inline comments and private JSDoc", () => {
    const result = lintSnippet(
      "bypass-valid.ts",
      [
        "// open592-lint-ignore(doc-comments-only): Document non-obvious bit layout invariant.",
        "/** Internal helper with an explicitly justified JSDoc comment. */",
        "function helper(): number {",
        "  /* open592-lint-ignore(doc-comments-only): Protocol revision 592 packs big-endian shorts here. */",
        "  return 1;",
        "}",
        "// open592-lint-ignore(require-public-jsdoc): Re-exported internal hook without public docs.",
        "export function run(): number {",
        "  return helper();",
        "}",
        "",
      ].join("\n"),
    );
    expect(result.status).toBe(0);
  });

  it("rejects unreasoned or unknown-rule open592-lint-ignore directives", () => {
    const shortReason = lintSnippet(
      "bypass-short.ts",
      "// open592-lint-ignore(doc-comments-only): short\n/** Public API. */\nexport const v = 1;\n",
    );
    expect(shortReason.status).not.toBe(0);
    expect(shortReason.output).toContain("at least 10 characters");

    const unknownRule = lintSnippet(
      "bypass-unknown.ts",
      "// open592-lint-ignore(nonexistent): Explaining why an unknown rule is bypassed.\n/** Public API. */\nexport const v = 1;\n",
    );
    expect(unknownRule.status).not.toBe(0);
    expect(unknownRule.output).toContain("Unknown open592 lint bypass rule");
  });

  it("enforces import ordering: external, @open592/ project, then local", () => {
    const valid = lintSnippet(
      "imports-valid.ts",
      [
        'import fs from "node:fs";',
        "",
        'import type { Logger } from "@open592/logging";',
        "",
        'import { helper } from "./helper.ts";',
        "",
        "/** Uses imports. */",
        "export function run(logger: Logger): string {",
        "  void fs;",
        "  void helper;",
        '  return typeof logger === "object" ? "ok" : "no";',
        "}",
        "",
      ].join("\n"),
    );
    expect(valid.status).toBe(0);

    const outOfOrder = lintSnippet(
      "imports-bad-order.ts",
      [
        'import type { Logger } from "@open592/logging";',
        'import fs from "node:fs";',
        "",
        "/** Uses imports. */",
        "export function run(logger: Logger): string {",
        "  void fs;",
        '  return typeof logger === "object" ? "ok" : "no";',
        "}",
        "",
      ].join("\n"),
    );
    expect(outOfOrder.status).not.toBe(0);
    expect(outOfOrder.output).toContain("open592(import-order)");

    const missingBlankLine = lintSnippet(
      "imports-no-gap.ts",
      [
        'import fs from "node:fs";',
        'import type { Logger } from "@open592/logging";',
        "",
        "/** Uses imports. */",
        "export function run(logger: Logger): string {",
        "  void fs;",
        '  return typeof logger === "object" ? "ok" : "no";',
        "}",
        "",
      ].join("\n"),
    );
    expect(missingBlankLine.status).not.toBe(0);
    expect(missingBlankLine.output).toContain("open592(import-order)");
  });

  it("enforces workspace layer-boundaries and timer isolation across protocol, engine, content, and world", () => {
    const repoRoot = resolveRepoRoot();
    const runVirtualPath = (
      relPath: string,
      content: string,
    ): { status: number; output: string } => {
      const dir = mkdtempSync(path.join(os.tmpdir(), "open592-layers-"));
      tempDirs.push(dir);
      const filePath = path.join(dir, relPath);
      mkdirSync(path.dirname(filePath), { recursive: true });
      writeFileSync(filePath, content, "utf8");
      const result = runCommand(
        "pnpm",
        [
          "exec",
          "oxlint",
          "-c",
          path.join(repoRoot, ".oxlintrc.json"),
          "--deny-warnings",
          filePath,
        ],
        { cwd: repoRoot, capture: true, allowFailure: true },
      );
      return { status: result.status, output: `${result.stdout}\n${result.stderr}` };
    };

    const engineImportsWorld = runVirtualPath(
      "packages/engine/src/bad.ts",
      'import type { WorldState } from "@open592/world";\n\n/** Bad. */\nexport type Bad = WorldState;\n',
    );
    expect(engineImportsWorld.status).not.toBe(0);
    expect(engineImportsWorld.output).toContain("open592(layer-boundaries)");

    const engineUsesTimer = runVirtualPath(
      "packages/engine/src/timer.ts",
      "/** Bad timer. */\nexport function bad(): void {\n  setTimeout(() => {}, 10);\n}\n",
    );
    expect(engineUsesTimer.status).not.toBe(0);
    expect(engineUsesTimer.output).toContain("open592(no-timers-in-engine)");

    const contentImportsNet = runVirtualPath(
      "packages/content/src/net.ts",
      'import net from "node:net";\n\n/** Bad net. */\nexport const ref = net;\n',
    );
    expect(contentImportsNet.status).not.toBe(0);
    expect(contentImportsNet.output).toContain("open592(layer-boundaries)");

    const worldImportsStorage = runVirtualPath(
      "services/world/src/sql.ts",
      'import type { Open592Storage } from "@open592/storage";\n\n/** Bad sql. */\nexport type BadSql = Open592Storage;\n',
    );
    expect(worldImportsStorage.status).not.toBe(0);
    expect(worldImportsStorage.output).toContain("open592(layer-boundaries)");
  });
});
