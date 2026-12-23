import { spawnSync } from "node:child_process";
import { existsSync } from "node:fs";
import path from "node:path";
import process from "node:process";

/** Options for spawning an external command without shell interpolation. */
export interface RunCommandOptions {
  /** Working directory for the spawned process. Defaults to repository root. */
  readonly cwd?: string;
  /** Additional environment variables merged with the current process environment. */
  readonly env?: Readonly<Record<string, string>>;
  /** When true, captures stdout and stderr instead of inheriting stdio. */
  readonly capture?: boolean;
  /** When true, allows non-zero exit codes without throwing. */
  readonly allowFailure?: boolean;
}

/** Result returned from executing an external command. */
export interface RunCommandResult {
  /** Process exit status code, or 1 when terminated by a signal. */
  readonly status: number;
  /** Captured standard output when capture mode is enabled. */
  readonly stdout: string;
  /** Captured standard error when capture mode is enabled. */
  readonly stderr: string;
}

/** Resolves the absolute root directory of the Open592 repository. */
export function resolveRepoRoot(): string {
  return path.resolve(import.meta.dirname, "..", "..");
}

/** Resolves a platform executable name, accounting for Windows binary extensions. */
export function resolveExecutable(command: string): string {
  if (process.platform !== "win32") {
    return command;
  }
  if (path.isAbsolute(command) || command.includes("\\") || command.includes("/")) {
    return command;
  }
  const whereResult = spawnSync("where.exe", [command], {
    encoding: "utf8",
    shell: false,
  });
  if (whereResult.status === 0 && whereResult.stdout.trim().length > 0) {
    const candidates = whereResult.stdout
      .split(/\r?\n/u)
      .map((line) => line.trim())
      .filter((line) => line.length > 0);
    const preferred = candidates.find((candidate) => /\.(exe|cmd|bat)$/iu.test(candidate));
    if (preferred !== undefined) {
      return preferred;
    }
    const first = candidates[0];
    if (first !== undefined) {
      return first;
    }
  }
  return command;
}

/** Resolves an LLVM toolchain executable such as clang-format or clang-tidy. */
export function resolveLlvmTool(toolName: string): string | undefined {
  const resolved = resolveExecutable(toolName);
  if (resolved !== toolName && existsSync(resolved)) {
    return resolved;
  }
  if (process.platform === "win32") {
    const llvmCandidate = path.join("C:\\Program Files\\LLVM\\bin", `${toolName}.exe`);
    if (existsSync(llvmCandidate)) {
      return llvmCandidate;
    }
  }
  if (process.platform !== "win32") {
    const whichResult = spawnSync("which", [toolName], {
      encoding: "utf8",
      shell: false,
    });
    if (whichResult.status === 0 && whichResult.stdout.trim().length > 0) {
      return whichResult.stdout.trim();
    }
  }
  if (process.platform === "darwin") {
    for (const prefix of ["/opt/homebrew/opt/llvm/bin", "/usr/local/opt/llvm/bin"]) {
      const llvmCandidate = path.join(prefix, toolName);
      if (existsSync(llvmCandidate)) {
        return llvmCandidate;
      }
    }
  }
  return undefined;
}

/** Executes a command with explicit argument arrays and no shell expansion. */
export function runCommand(
  command: string,
  args: readonly string[],
  options: RunCommandOptions = {},
): RunCommandResult {
  const cwd = options.cwd ?? resolveRepoRoot();
  const executable = resolveExecutable(command);
  const env: NodeJS.ProcessEnv =
    options.env === undefined ? process.env : { ...process.env, ...options.env };
  const isWindowsBatch = process.platform === "win32" && /\.(bat|cmd)$/iu.test(executable);
  const spawnBinary = isWindowsBatch ? "cmd.exe" : executable;
  const spawnArgs = isWindowsBatch ? ["/d", "/c", executable, ...args] : [...args];
  const result = spawnSync(spawnBinary, spawnArgs, {
    cwd,
    env,
    encoding: "utf8",
    shell: false,
    stdio: options.capture === true ? "pipe" : "inherit",
  });
  if (result.error !== undefined) {
    throw new Error(`Failed to execute ${command}: ${result.error.message}`);
  }
  const status = result.status ?? 1;
  const output: RunCommandResult = {
    status,
    stdout: result.stdout,
    stderr: result.stderr,
  };
  if (status !== 0 && options.allowFailure !== true) {
    throw new Error(`Command failed (${status}): ${command} ${args.join(" ")}`);
  }
  return output;
}

/** Resolves the Gradle wrapper executable for the current operating system. */
export function resolveGradleWrapper(clientDir: string): string {
  const wrapperName = process.platform === "win32" ? "gradlew.bat" : "gradlew";
  return path.join(clientDir, wrapperName);
}
