import { resolveRepoRoot, runCommand } from "./lib/proc.ts";

/** Runs the native TypeScript 7 compiler in typecheck-only mode across the workspace. */
export function runTypecheck(): void {
  const repoRoot = resolveRepoRoot();
  runCommand("pnpm", ["exec", "tsc", "--noEmit", "-p", "tsconfig.json"], { cwd: repoRoot });
  runCommand("pnpm", ["exec", "tsc", "--noEmit", "-p", "packages/logging/tsconfig.json"], {
    cwd: repoRoot,
  });
  runCommand("pnpm", ["exec", "tsc", "--noEmit", "-p", "packages/protocol/tsconfig.json"], {
    cwd: repoRoot,
  });
  runCommand("pnpm", ["exec", "tsc", "--noEmit", "-p", "packages/engine/tsconfig.json"], {
    cwd: repoRoot,
  });
  runCommand("pnpm", ["exec", "tsc", "--noEmit", "-p", "packages/content/tsconfig.json"], {
    cwd: repoRoot,
  });
  runCommand("pnpm", ["exec", "tsc", "--noEmit", "-p", "packages/coordinator-api/tsconfig.json"], {
    cwd: repoRoot,
  });
  runCommand("pnpm", ["exec", "tsc", "--noEmit", "-p", "packages/storage/tsconfig.json"], {
    cwd: repoRoot,
  });
  runCommand("pnpm", ["exec", "tsc", "--noEmit", "-p", "services/assets/tsconfig.json"], {
    cwd: repoRoot,
  });
  runCommand("pnpm", ["exec", "tsc", "--noEmit", "-p", "services/coordinator/tsconfig.json"], {
    cwd: repoRoot,
  });
  runCommand("pnpm", ["exec", "tsc", "--noEmit", "-p", "services/world/tsconfig.json"], {
    cwd: repoRoot,
  });
  runCommand("pnpm", ["exec", "tsc", "--noEmit", "-p", "server/tsconfig.json"], { cwd: repoRoot });
}

if (import.meta.main) {
  runTypecheck();
}
