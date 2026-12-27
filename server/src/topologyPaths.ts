import fs from "node:fs";
import path from "node:path";

function firstExisting(candidates: readonly string[], kind: "dir" | "file"): string | undefined {
  for (const candidate of candidates) {
    const resolved = path.resolve(candidate);
    if (!fs.existsSync(resolved)) {
      continue;
    }
    const stat = fs.statSync(resolved);
    if (kind === "dir" ? stat.isDirectory() : stat.isFile()) {
      return resolved;
    }
  }
  return undefined;
}

function resolveNonfreeRoot(raw: string | undefined, parentDir: string): string | undefined {
  const trimmed = raw?.trim();
  if (trimmed !== undefined && trimmed.length > 0) {
    const resolved = path.resolve(trimmed);
    if (path.basename(resolved) === "ClientFiles") {
      return path.dirname(resolved);
    }
    return resolved;
  }
  return firstExisting([path.join(parentDir, "open592-nonfree")], "dir");
}

/** Resolves the {@code ClientFiles/} directory from {@code OPEN592_NONFREE_DIR} or sibling {@code open592-nonfree}. */
export function resolveClientFilesDir(
  rawNonfree: string | undefined,
  parentDir: string,
): string | undefined {
  const trimmed = rawNonfree?.trim();
  if (trimmed !== undefined && trimmed.length > 0) {
    const explicit = path.resolve(trimmed);
    const nested = path.join(explicit, "ClientFiles");
    return fs.existsSync(nested) && fs.statSync(nested).isDirectory() ? nested : explicit;
  }
  return firstExisting([path.join(parentDir, "open592-nonfree", "ClientFiles")], "dir");
}

/** Resolves the revision-592 cache directory, preferring {@code open592-nonfree/cache/original}. */
export function resolveCacheDir(
  rawCacheDir: string | undefined,
  rawNonfree: string | undefined,
  parentDir: string,
): string | undefined {
  const trimmed = rawCacheDir?.trim();
  if (trimmed !== undefined && trimmed.length > 0) {
    return path.resolve(trimmed);
  }
  const nonfreeRoot = resolveNonfreeRoot(rawNonfree, parentDir);
  const candidates: string[] = [];
  if (nonfreeRoot !== undefined) {
    candidates.push(path.join(nonfreeRoot, "cache", "original"));
  }
  candidates.push(
    path.join(parentDir, "open592-nonfree", "cache", "original"),
    path.join(parentDir, "file-server", "etc", "cache"),
    path.join(parentDir, "rs2-file-server", "cache"),
  );
  return firstExisting(candidates, "dir");
}

/** Resolves the Archive 5 XTEA {@code keys.json} path, preferring {@code <cacheDir>/keys.json}. */
export function resolveXteaKeysPath(
  rawKeysPath: string | undefined,
  cacheDir: string | undefined,
  rawNonfree: string | undefined,
  parentDir: string,
): string | undefined {
  const trimmed = rawKeysPath?.trim();
  if (trimmed !== undefined && trimmed.length > 0) {
    return path.resolve(trimmed);
  }
  const nonfreeRoot = resolveNonfreeRoot(rawNonfree, parentDir);
  const candidates: string[] = [];
  if (cacheDir !== undefined) {
    candidates.push(path.join(cacheDir, "keys.json"));
  }
  if (nonfreeRoot !== undefined) {
    candidates.push(
      path.join(nonfreeRoot, "cache", "original", "keys.json"),
      path.join(nonfreeRoot, "reference", "cache", "derived", "keys.json"),
    );
  }
  candidates.push(
    path.join(parentDir, "open592-nonfree", "cache", "original", "keys.json"),
    path.join(parentDir, "open592-nonfree", "reference", "cache", "derived", "keys.json"),
  );
  return firstExisting(candidates, "file");
}
