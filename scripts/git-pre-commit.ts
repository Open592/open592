import { resolveRepoRoot, runCommand } from "./lib/proc.ts";

/** Runs formatting and lint verification prior to creating a git commit. */
export function runPreCommitChecks(): void {
  const repoRoot = resolveRepoRoot();
  runCommand("node", ["scripts/fmt.ts", "--check"], { cwd: repoRoot });
  runCommand("node", ["scripts/lint.ts"], { cwd: repoRoot });
  runCommand("node", ["scripts/typecheck.ts"], { cwd: repoRoot });
}

if (import.meta.main) {
  runPreCommitChecks();
}
