import { existsSync } from "node:fs";
import path from "node:path";

import { resolveGradleWrapper, resolveRepoRoot, runCommand } from "./lib/proc.ts";

/** Builds all monorepo components: TypeScript server, Java client, native libraries, and docs. */
export function runBuild(): void {
  const repoRoot = resolveRepoRoot();

  runCommand("pnpm", ["--dir", "packages/logging", "build"], { cwd: repoRoot });
  runCommand("pnpm", ["--dir", "packages/protocol", "build"], { cwd: repoRoot });
  runCommand("pnpm", ["--dir", "packages/engine", "build"], { cwd: repoRoot });
  runCommand("pnpm", ["--dir", "packages/content", "build"], { cwd: repoRoot });
  runCommand("pnpm", ["--dir", "packages/coordinator-api", "build"], { cwd: repoRoot });
  runCommand("pnpm", ["--dir", "packages/storage", "build"], { cwd: repoRoot });
  runCommand("pnpm", ["--dir", "services/assets", "build"], { cwd: repoRoot });
  runCommand("pnpm", ["--dir", "services/coordinator", "build"], { cwd: repoRoot });
  runCommand("pnpm", ["--dir", "services/world", "build"], { cwd: repoRoot });
  runCommand("pnpm", ["--dir", "server", "build"], { cwd: repoRoot });

  const clientDir = path.join(repoRoot, "client");
  const gradlew = resolveGradleWrapper(clientDir);
  if (existsSync(gradlew)) {
    runCommand(gradlew, ["build", "--no-daemon"], { cwd: clientDir });
  }

  const nativesDir = path.join(repoRoot, "natives");
  if (existsSync(path.join(nativesDir, "CMakeLists.txt"))) {
    const buildDir = path.join(nativesDir, "build");
    runCommand("cmake", ["-S", nativesDir, "-B", buildDir, "-DCMAKE_BUILD_TYPE=Release"], {
      cwd: repoRoot,
    });
    runCommand("cmake", ["--build", buildDir, "--config", "Release"], { cwd: repoRoot });
  }

  runCommand("pnpm", ["--dir", "docs-site", "build"], { cwd: repoRoot });
}

if (import.meta.main) {
  runBuild();
}
