import { existsSync } from "node:fs";
import { glob } from "node:fs/promises";
import path from "node:path";
import process from "node:process";

import { resolveGradleWrapper, resolveLlvmTool, resolveRepoRoot, runCommand } from "./lib/proc.ts";

async function collectFiles(repoRoot: string, pattern: string): Promise<string[]> {
  const results: string[] = [];
  for await (const entry of glob(pattern, { cwd: repoRoot })) {
    results.push(path.join(repoRoot, entry));
  }
  return results.toSorted();
}

/** Runs or verifies code formatting across TypeScript, Java, C/C++, and build files. */
export async function runFormat(checkOnly: boolean): Promise<void> {
  const repoRoot = resolveRepoRoot();

  const oxfmtArgs = checkOnly ? ["exec", "oxfmt", "--check", "."] : ["exec", "oxfmt", "."];
  runCommand("pnpm", oxfmtArgs, { cwd: repoRoot });

  const justArgs = checkOnly ? ["--fmt", "--check", "--unstable"] : ["--fmt", "--unstable"];
  runCommand("just", justArgs, { cwd: repoRoot });

  const nativeFiles = (await collectFiles(repoRoot, "natives/**/*.{cpp,hpp,mm}")).filter(
    (filePath) => !filePath.replaceAll("\\", "/").includes("/natives/build/"),
  );
  if (nativeFiles.length > 0) {
    const clangFormat = resolveLlvmTool("clang-format");
    if (clangFormat === undefined) {
      throw new Error("clang-format is required to format native C/C++ sources.");
    }
    const formatArgs = checkOnly
      ? ["--dry-run", "--Werror", ...nativeFiles]
      : ["-i", ...nativeFiles];
    runCommand(clangFormat, formatArgs, { cwd: repoRoot });
  }

  const clientDir = path.join(repoRoot, "client");
  const gradlew = resolveGradleWrapper(clientDir);
  if (existsSync(gradlew)) {
    const gradleTask = checkOnly ? "spotlessCheck" : "spotlessApply";
    runCommand(gradlew, [gradleTask, "--no-daemon"], { cwd: clientDir });
  }
}

if (import.meta.main) {
  const checkOnly = process.argv.includes("--check");
  await runFormat(checkOnly);
}
