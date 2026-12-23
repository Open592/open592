import { existsSync } from "node:fs";
import path from "node:path";
import process from "node:process";

import { resolveGradleWrapper, resolveRepoRoot, runCommand } from "./lib/proc.ts";

function hasFlag(args: readonly string[], flagName: string): boolean {
  return args.some((token) => token === flagName || token.startsWith(`${flagName}=`));
}

function resolveDefaultNonfreeDir(repoRoot: string): string {
  const fromEnv = process.env["OPEN592_NONFREE_DIR"]?.trim();
  if (fromEnv !== undefined && fromEnv.length > 0) {
    return path.resolve(fromEnv);
  }
  const sibling = path.resolve(repoRoot, "..", "open592-nonfree");
  if (existsSync(sibling)) {
    return sibling;
  }
  throw new Error(
    "Unable to locate open592-nonfree corpus. Pass --nonfree <dir> or set OPEN592_NONFREE_DIR.",
  );
}

function ensureStagedNatives(repoRoot: string): string {
  const nativesDir = path.join(repoRoot, "natives");
  const buildDir = path.join(nativesDir, "build");
  const distDir = path.join(buildDir, "dist");
  if (!existsSync(distDir) && existsSync(path.join(nativesDir, "CMakeLists.txt"))) {
    runCommand("cmake", ["-S", nativesDir, "-B", buildDir, "-DCMAKE_BUILD_TYPE=Release"], {
      cwd: repoRoot,
    });
    runCommand("cmake", ["--build", buildDir, "--config", "Release"], { cwd: repoRoot });
  }
  return distDir;
}

function resolveDefaultOutDir(
  clientDir: string,
  command: string,
  forwardArgs: readonly string[],
): string | undefined {
  if (command === "decompile" || command === "deob") {
    return path.join(clientDir, "build", "open592-sources");
  }
  if (command === "recompile" || (command === "run" && hasFlag(forwardArgs, "--recompiled"))) {
    return path.join(clientDir, "build", "open592-recompiled");
  }
  if (command === "build" || command === "run") {
    return path.join(clientDir, "build", "open592-client");
  }
  return undefined;
}

/** Installs and invokes the JDK 27 Open592 client pipeline CLI with workspace defaults. */
export function runClientPipeline(rawArgs: readonly string[]): void {
  const command = rawArgs[0];
  if (command === undefined || command.trim().length === 0) {
    throw new Error(
      "Usage: node scripts/client.ts <verify|decompile|deob|recompile|validate-mappings|build|run> [options]",
    );
  }

  const repoRoot = resolveRepoRoot();
  const clientDir = path.join(repoRoot, "client");
  const gradlew = resolveGradleWrapper(clientDir);
  runCommand(gradlew, [":pipeline:installDist", "--no-daemon"], { cwd: clientDir });

  const forwardArgs: string[] = [command, ...rawArgs.slice(1)];
  if (!hasFlag(forwardArgs, "--nonfree")) {
    forwardArgs.push("--nonfree", resolveDefaultNonfreeDir(repoRoot));
  }

  const defaultOut = resolveDefaultOutDir(clientDir, command, forwardArgs);
  if (defaultOut !== undefined && !hasFlag(forwardArgs, "--out")) {
    forwardArgs.push("--out", defaultOut);
  }

  const needsMappings =
    command === "deob" ||
    command === "recompile" ||
    command === "validate-mappings" ||
    (command === "run" && hasFlag(forwardArgs, "--recompiled"));
  const defaultMappingsDir = path.join(clientDir, "mappings");
  if (needsMappings && !hasFlag(forwardArgs, "--mappings") && existsSync(defaultMappingsDir)) {
    forwardArgs.push("--mappings", defaultMappingsDir);
  }

  if (command === "run" && !hasFlag(forwardArgs, "--natives")) {
    const nativesDist = ensureStagedNatives(repoRoot);
    forwardArgs.push("--natives", nativesDist);
  }

  const launcherName = process.platform === "win32" ? "pipeline.bat" : "pipeline";
  const launcherPath = path.join(
    clientDir,
    "pipeline",
    "build",
    "install",
    "pipeline",
    "bin",
    launcherName,
  );
  runCommand(launcherPath, forwardArgs, { cwd: repoRoot });
}

if (import.meta.main) {
  runClientPipeline(process.argv.slice(2));
}
