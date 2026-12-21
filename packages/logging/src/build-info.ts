import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, readFileSync, statSync } from "node:fs";
import path from "node:path";

import type { BuildInfo } from "./types.ts";

const MANIFEST_HEADER = "open592-dirty-v1";
const FALLBACK_VERSION = "0.0.0-unknown";
const FALLBACK_COMMIT = "unknown";
const SHORT_HASH_LENGTH = 12;
const SHA256_HEX_PATTERN = /^[0-9a-f]{64}$/u;

interface DirtyStatusEntry {
  readonly xy: string;
  readonly filePath: string;
  readonly origPath: string | undefined;
}

let cachedBuildInfo: BuildInfo | undefined;

function compareCodeUnits(left: string, right: string): number {
  if (left < right) {
    return -1;
  }
  if (left > right) {
    return 1;
  }
  return 0;
}

function runGit(repoRoot: string, args: readonly string[]): string | undefined {
  const result = spawnSync("git", args, {
    cwd: repoRoot,
    encoding: "utf8",
    shell: false,
    maxBuffer: 64 * 1024 * 1024,
  });
  if (result.error !== undefined || result.status !== 0) {
    return undefined;
  }
  return result.stdout.replaceAll("\r\n", "\n");
}

function readVersionFile(repoRoot: string): string {
  const versionPath = path.join(repoRoot, "VERSION");
  if (!existsSync(versionPath)) {
    return FALLBACK_VERSION;
  }
  const trimmed = readFileSync(versionPath, "utf8").trim();
  return trimmed.length > 0 ? trimmed : FALLBACK_VERSION;
}

function parsePorcelainEntries(stdout: string): DirtyStatusEntry[] {
  const entries: DirtyStatusEntry[] = [];
  for (const rawLine of stdout.split("\n")) {
    if (rawLine.length < 4) {
      continue;
    }
    const xy = rawLine.slice(0, 2);
    const rest = rawLine.slice(3);
    const isRenameOrCopy = xy[0] === "R" || xy[0] === "C";
    const arrowIndex = isRenameOrCopy ? rest.indexOf(" -> ") : -1;
    if (arrowIndex >= 0) {
      const origPath = rest.slice(0, arrowIndex).replaceAll("\\", "/");
      const filePath = rest.slice(arrowIndex + 4).replaceAll("\\", "/");
      entries.push({ xy, filePath, origPath });
    } else {
      entries.push({ xy, filePath: rest.replaceAll("\\", "/"), origPath: undefined });
    }
  }
  entries.sort((left, right) => {
    const byPath = compareCodeUnits(left.filePath, right.filePath);
    if (byPath !== 0) {
      return byPath;
    }
    const byStatus = compareCodeUnits(left.xy, right.xy);
    if (byStatus !== 0) {
      return byStatus;
    }
    return compareCodeUnits(left.origPath ?? "", right.origPath ?? "");
  });
  return entries;
}

function readStagedIndexMap(repoRoot: string): ReadonlyMap<string, string> {
  const stdout = runGit(repoRoot, ["-c", "core.quotepath=false", "ls-files", "--stage"]);
  if (stdout === undefined) {
    return new Map();
  }
  const grouped = new Map<string, string[]>();
  for (const rawLine of stdout.split("\n")) {
    const tabIndex = rawLine.indexOf("\t");
    if (tabIndex <= 0) {
      continue;
    }
    const meta = rawLine.slice(0, tabIndex).trim().split(/\s+/u);
    if (meta.length < 3) {
      continue;
    }
    const mode = meta[0];
    const oid = meta[1];
    const stage = meta[2];
    if (mode === undefined || oid === undefined || stage === undefined) {
      continue;
    }
    const filePath = rawLine.slice(tabIndex + 1).replaceAll("\\", "/");
    const token = `${mode}:${oid}:${stage}`;
    const existing = grouped.get(filePath);
    if (existing === undefined) {
      grouped.set(filePath, [token]);
    } else {
      existing.push(token);
    }
  }
  const result = new Map<string, string>();
  for (const [filePath, tokens] of grouped.entries()) {
    tokens.sort(compareCodeUnits);
    result.set(filePath, tokens.join(","));
  }
  return result;
}

function hashWorktreeFile(fullPath: string): string {
  if (!existsSync(fullPath)) {
    return "missing";
  }
  const stats = statSync(fullPath);
  if (stats.isDirectory()) {
    return "dir";
  }
  const hash = createHash("sha256");
  hash.update(readFileSync(fullPath));
  return hash.digest("hex");
}

function buildDirtyManifest(
  repoRoot: string,
  commit: string,
  entries: readonly DirtyStatusEntry[],
): string {
  const needsIndex = entries.some((entry) => entry.xy[0] !== " " && entry.xy[0] !== "?");
  const stagedByPath = needsIndex ? readStagedIndexMap(repoRoot) : new Map<string, string>();
  const lines: string[] = [MANIFEST_HEADER, `commit ${commit}`];

  for (const entry of entries) {
    const pathSpec =
      entry.origPath === undefined ? entry.filePath : `${entry.filePath} <- ${entry.origPath}`;
    const isStaged = entry.xy[0] !== " " && entry.xy[0] !== "?";
    const indexToken = isStaged ? (stagedByPath.get(entry.filePath) ?? "-") : "-";
    const worktreeToken = hashWorktreeFile(path.join(repoRoot, entry.filePath));
    lines.push(`${entry.xy} ${pathSpec} index=${indexToken} worktree=${worktreeToken}`);
  }

  return `${lines.join("\n")}\n`;
}

function findCheckoutRoot(startDir: string): string {
  let cursor = path.resolve(startDir);
  let previous = "";
  while (cursor !== previous) {
    if (existsSync(path.join(cursor, "VERSION")) || existsSync(path.join(cursor, ".git"))) {
      return cursor;
    }
    previous = cursor;
    cursor = path.dirname(cursor);
  }
  return path.resolve(startDir);
}

function parseBuildInfoObject(raw: unknown): BuildInfo | undefined {
  if (typeof raw !== "object" || raw === null) {
    return undefined;
  }
  const version: unknown = Reflect.get(raw, "version");
  const commit: unknown = Reflect.get(raw, "commit");
  const dirty: unknown = Reflect.get(raw, "dirty");
  const dirtyHash: unknown = Reflect.get(raw, "dirty_hash");
  if (typeof version !== "string" || version.length === 0) {
    return undefined;
  }
  if (typeof commit !== "string" || commit.length === 0) {
    return undefined;
  }
  if (typeof dirty !== "boolean") {
    return undefined;
  }
  if (dirty) {
    if (typeof dirtyHash !== "string" || !SHA256_HEX_PATTERN.test(dirtyHash)) {
      return undefined;
    }
    return { version, commit, dirty: true, dirty_hash: dirtyHash };
  }
  return { version, commit, dirty: false };
}

/** Loads a build-time {@link BuildInfo} JSON artifact from disk, returning undefined if absent or invalid. */
export function loadBakedBuildInfo(filePath: string): BuildInfo | undefined {
  if (!existsSync(filePath)) {
    return undefined;
  }
  try {
    const parsed: unknown = JSON.parse(readFileSync(filePath, "utf8"));
    return parseBuildInfoObject(parsed);
  } catch {
    return undefined;
  }
}

/** Computes canonical {@link BuildInfo} (version, HEAD commit, dirty flag, and SHA-256 dirty manifest hash) for a checkout. */
export function computeBuildInfo(repoRoot?: string): BuildInfo {
  const resolvedRoot =
    repoRoot === undefined ? findCheckoutRoot(import.meta.dirname) : path.resolve(repoRoot);
  const version = readVersionFile(resolvedRoot);
  const rawCommit = runGit(resolvedRoot, ["rev-parse", "HEAD"]);
  const commit =
    rawCommit !== undefined && rawCommit.trim().length > 0 ? rawCommit.trim() : FALLBACK_COMMIT;
  const statusStdout = runGit(resolvedRoot, [
    "-c",
    "core.quotepath=false",
    "status",
    "--porcelain=v1",
    "--untracked-files=all",
  ]);
  if (statusStdout === undefined) {
    return { version, commit, dirty: false };
  }
  const entries = parsePorcelainEntries(statusStdout);
  if (entries.length === 0) {
    return { version, commit, dirty: false };
  }
  const manifest = buildDirtyManifest(resolvedRoot, commit, entries);
  const dirtyHash = createHash("sha256").update(manifest, "utf8").digest("hex");
  return {
    version,
    commit,
    dirty: true,
    dirty_hash: dirtyHash,
  };
}

/** Returns the cached process {@link BuildInfo}, preferring a baked dist artifact when compiled. */
export function getBuildInfo(): BuildInfo {
  if (cachedBuildInfo !== undefined) {
    return cachedBuildInfo;
  }
  if (path.basename(import.meta.dirname) === "dist") {
    const baked = loadBakedBuildInfo(path.join(import.meta.dirname, "build-info.json"));
    if (baked !== undefined) {
      cachedBuildInfo = baked;
      return baked;
    }
  }
  cachedBuildInfo = computeBuildInfo();
  return cachedBuildInfo;
}

/** Formats a compact SemVer 2.0.0 build tag such as {@code 0.0.1+74e1214a9b2c} or {@code 0.0.1+74e1214a9b2c.dirty.a1b2c3d4e5f6}. */
export function formatBuildTag(build: BuildInfo): string {
  const shortCommit =
    build.commit === FALLBACK_COMMIT ? FALLBACK_COMMIT : build.commit.slice(0, SHORT_HASH_LENGTH);
  if (build.dirty && build.dirty_hash !== undefined) {
    return `${build.version}+${shortCommit}.dirty.${build.dirty_hash.slice(0, SHORT_HASH_LENGTH)}`;
  }
  return `${build.version}+${shortCommit}`;
}
