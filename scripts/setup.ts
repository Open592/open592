import { chmodSync, existsSync } from "node:fs";
import path from "node:path";
import process from "node:process";

import { resolveRepoRoot, runCommand } from "./lib/proc.ts";

/** Configures cross-platform repository git settings, hooks, and workspace dependencies. */
export function setupRepository(): void {
  const repoRoot = resolveRepoRoot();
  const gitSettings: ReadonlyArray<readonly [string, string]> = [
    ["core.autocrlf", "false"],
    ["core.eol", "lf"],
    ["core.safecrlf", "warn"],
    ["core.longpaths", "true"],
    ["core.hooksPath", ".githooks"],
  ];

  for (const [key, value] of gitSettings) {
    runCommand("git", ["config", "--local", key, value], { cwd: repoRoot });
  }

  if (process.platform !== "win32") {
    const hooksDir = path.join(repoRoot, ".githooks");
    for (const hook of ["commit-msg", "pre-commit"]) {
      const hookPath = path.join(hooksDir, hook);
      if (existsSync(hookPath)) {
        chmodSync(hookPath, 0o755);
      }
    }
  }

  runCommand("pnpm", ["install"], { cwd: repoRoot });
}

if (import.meta.main) {
  setupRepository();
}
