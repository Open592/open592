import { rmSync } from "node:fs";
import path from "node:path";

import { resolveRepoRoot } from "./lib/proc.ts";

/** Removes local build artifacts across TypeScript, Java, native, and documentation targets. */
export function cleanWorkspace(): void {
  const repoRoot = resolveRepoRoot();
  const targets = [
    "packages/logging/dist",
    "packages/protocol/dist",
    "packages/engine/dist",
    "packages/content/dist",
    "packages/coordinator-api/dist",
    "packages/storage/dist",
    "services/assets/dist",
    "services/coordinator/dist",
    "services/world/dist",
    "server/dist",
    "natives/build",
    "docs-site/dist",
    "docs-site/.astro",
    "client/build",
  ];
  for (const relativeTarget of targets) {
    rmSync(path.join(repoRoot, relativeTarget), { force: true, recursive: true });
  }
}

if (import.meta.main) {
  cleanWorkspace();
}
