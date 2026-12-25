import { existsSync } from "node:fs";
import path from "node:path";

import { resolveGradleWrapper, resolveRepoRoot, runCommand } from "./lib/proc.ts";
import { lintMermaidDiagrams } from "./lint-mermaid.ts";
import { lintNativeSources } from "./lint-natives.ts";
import { lintRepositoryPolicies } from "./lint-repo.ts";

/** Runs all language linters, custom AST rules, and comment policy checks. */
export async function runLint(): Promise<void> {
  const repoRoot = resolveRepoRoot();

  const astroTypesPath = path.join(repoRoot, "docs-site", ".astro", "types.d.ts");
  if (!existsSync(astroTypesPath)) {
    runCommand("pnpm", ["--dir", "docs-site", "exec", "astro", "sync"], { cwd: repoRoot });
  }

  runCommand("pnpm", ["exec", "oxlint", "--type-aware", "--deny-warnings"], { cwd: repoRoot });
  runCommand("pnpm", ["exec", "markdownlint-cli2", "README.md", "AGENTS.md", "docs/**/*.md"], {
    cwd: repoRoot,
  });

  await lintNativeSources();
  await lintRepositoryPolicies();
  await lintMermaidDiagrams();

  const clientDir = path.join(repoRoot, "client");
  const gradlew = resolveGradleWrapper(clientDir);
  if (existsSync(gradlew)) {
    runCommand(gradlew, ["checkstyleMain", "checkstyleTest", "--no-daemon"], {
      cwd: clientDir,
    });
  }
}

if (import.meta.main) {
  await runLint();
}
