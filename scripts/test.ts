import { existsSync } from "node:fs";
import path from "node:path";

import { resolveGradleWrapper, resolveRepoRoot, runCommand } from "./lib/proc.ts";

/** Executes unit test suites across TypeScript, Java, and C++23 native modules. */
export function runTests(): void {
  const repoRoot = resolveRepoRoot();

  runCommand("pnpm", ["exec", "vitest", "run"], { cwd: repoRoot });

  const clientDir = path.join(repoRoot, "client");
  const gradlew = resolveGradleWrapper(clientDir);
  if (existsSync(gradlew)) {
    runCommand(gradlew, ["test", "--no-daemon"], { cwd: clientDir });
  }

  const nativesDir = path.join(repoRoot, "natives");
  if (existsSync(path.join(nativesDir, "CMakeLists.txt"))) {
    const buildDir = path.join(nativesDir, "build");
    runCommand("cmake", ["-S", nativesDir, "-B", buildDir, "-DCMAKE_BUILD_TYPE=Release"], {
      cwd: repoRoot,
    });
    runCommand("cmake", ["--build", buildDir, "--config", "Release"], { cwd: repoRoot });
    runCommand("ctest", ["--test-dir", buildDir, "-C", "Release", "--output-on-failure"], {
      cwd: repoRoot,
    });
  }
}

if (import.meta.main) {
  runTests();
}
