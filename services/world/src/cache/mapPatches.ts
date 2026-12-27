import { createHash } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { crc32 } from "node:zlib";

import { encodeGzipContainer, nameHash, wireContainer } from "./container.ts";
import type {
  LoadedMapPatchOverlay,
  MapPatchEntry,
  MapPatchKind,
  MapPatchManifest,
  MapPatchTier,
} from "./mapPatchTypes.ts";
import { encodeReferenceTable } from "./referenceTable.ts";
import type { GroupEntry, ReferenceTable } from "./referenceTable.ts";

export type {
  LoadedMapPatchOverlay,
  MapPatchEntry,
  MapPatchKind,
  MapPatchManifest,
  MapPatchTier,
} from "./mapPatchTypes.ts";

/** Archive index containing revision-592 map terrain ({@code m<x>_<z>}) and scenery ({@code l<x>_<z>}) groups. */
export const MAP_ARCHIVE_ID = 5;

const MANIFEST_FILENAME = "manifest.json";
const SUPPORTED_SCHEMA_VERSION = 1;

function toSignedInt32(value: number): number {
  const unsigned = value >>> 0;
  return unsigned >= 0x8000_0000 ? unsigned - 0x1_0000_0000 : unsigned;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function expectInt(record: Record<string, unknown>, field: string, ctx: string): number {
  const value = record[field];
  if (typeof value !== "number" || !Number.isInteger(value)) {
    throw new TypeError(`Invalid integer field "${field}" in ${ctx}`);
  }
  return value;
}

function expectStr(record: Record<string, unknown>, field: string, ctx: string): string {
  const value = record[field];
  if (typeof value !== "string" || value.trim().length === 0) {
    throw new TypeError(`Invalid string field "${field}" in ${ctx}`);
  }
  return value;
}

function parseKind(raw: string, ctx: string): MapPatchKind {
  if (raw === "proven_empty" || raw === "donor_stitched") {
    return raw;
  }
  throw new Error(`Unsupported map patch kind "${raw}" in ${ctx}`);
}

function parseTier(raw: string, ctx: string): MapPatchTier {
  switch (raw) {
    case "exact_empty":
    case "T1_near_identical":
    case "T2_high_fidelity":
    case "T3_filtered_post592":
    case "T4_approx":
      return raw;
    default:
      throw new Error(`Unsupported map patch tier "${raw}" in ${ctx}`);
  }
}

function parsePatchEntry(raw: unknown, index: number): MapPatchEntry {
  const ctx = `map-patches manifest entry[${index}]`;
  if (!isRecord(raw)) {
    throw new TypeError(`Expected object for ${ctx}`);
  }
  const name = expectStr(raw, "name", ctx);
  const mapX = expectInt(raw, "mapX", ctx);
  const mapZ = expectInt(raw, "mapZ", ctx);
  const mapsquare = expectInt(raw, "mapsquare", ctx);
  if (mapsquare !== (((mapX & 0xff) << 8) | (mapZ & 0xff))) {
    throw new Error(`Mapsquare mismatch for ${name}: got ${mapsquare}`);
  }
  const file = expectStr(raw, "file", ctx);
  if (path.basename(file) !== file || file.includes("..")) {
    throw new Error(`Unsafe patch filename "${file}" in ${ctx}`);
  }
  return {
    name,
    mapX,
    mapZ,
    mapsquare,
    groupId: expectInt(raw, "groupId", ctx),
    file,
    sha256: expectStr(raw, "sha256", ctx).toLowerCase(),
    originalVersion: expectInt(raw, "originalVersion", ctx),
    patchedVersion: expectInt(raw, "patchedVersion", ctx),
    originalCrc: expectInt(raw, "originalCrc", ctx),
    patchedCrc: expectInt(raw, "patchedCrc", ctx),
    kind: parseKind(expectStr(raw, "kind", ctx), ctx),
    tier: parseTier(expectStr(raw, "tier", ctx), ctx),
  };
}

function parseManifest(manifestPath: string): MapPatchManifest {
  const parsed: unknown = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
  if (!isRecord(parsed)) {
    throw new TypeError(`Invalid map-patches manifest at ${manifestPath}`);
  }
  const schemaVersion = expectInt(parsed, "schemaVersion", manifestPath);
  if (schemaVersion !== SUPPORTED_SCHEMA_VERSION) {
    throw new Error(
      `Unsupported map-patches schemaVersion ${schemaVersion} in ${manifestPath} (expected ${SUPPORTED_SCHEMA_VERSION})`,
    );
  }
  const patchedArchive5Version = expectInt(parsed, "patchedArchive5Version", manifestPath);
  const rawPatches = parsed["patches"];
  if (!Array.isArray(rawPatches)) {
    throw new TypeError(`Missing patches array in ${manifestPath}`);
  }
  return {
    schemaVersion,
    patchedArchive5Version,
    patches: rawPatches.map((entry, idx) => parsePatchEntry(entry, idx)),
  };
}

function buildPatchedArchive5Table(
  baseTable: ReferenceTable,
  patchedVersion: number,
  byGroupId: ReadonlyMap<number, MapPatchEntry>,
): ReferenceTable {
  const groups: GroupEntry[] = [];
  const byId = new Map<number, GroupEntry>();
  const byNameHash = new Map<number, GroupEntry>();
  for (const baseGroup of baseTable.groups) {
    const patch = byGroupId.get(baseGroup.groupId);
    const entry: GroupEntry =
      patch === undefined
        ? baseGroup
        : { ...baseGroup, crc: toSignedInt32(patch.patchedCrc), version: patch.patchedVersion };
    groups.push(entry);
    byId.set(entry.groupId, entry);
    if (entry.nameHash !== undefined) {
      byNameHash.set(entry.nameHash, entry);
    }
  }
  return {
    protocol: baseTable.protocol,
    version: patchedVersion,
    flags: baseTable.flags,
    groups,
    byId,
    byNameHash,
  };
}

/** Resolves the Archive 5 map-patches directory from env overrides or sibling {@code ../map-patches}. */
export function resolveMapPatchesDir(
  cacheDir: string | undefined,
  env: Readonly<Record<string, string | undefined>> = {},
): string | undefined {
  const originalOnly = env["OPEN592_ORIGINAL_CACHE_ONLY"]?.trim().toLowerCase();
  if (originalOnly === "1" || originalOnly === "true" || originalOnly === "yes") {
    return undefined;
  }
  const explicit = env["OPEN592_MAP_PATCHES_DIR"]?.trim();
  if (explicit !== undefined && explicit.length > 0) {
    return path.resolve(explicit);
  }
  if (cacheDir === undefined) {
    return undefined;
  }
  const siblingDir = path.resolve(cacheDir, "..", "map-patches");
  const manifestPath = path.join(siblingDir, MANIFEST_FILENAME);
  return fs.existsSync(manifestPath) && fs.statSync(manifestPath).isFile() ? siblingDir : undefined;
}

function verifyAndLoadPatchFile(
  resolvedDir: string,
  entry: MapPatchEntry,
  baseArchive5Table: ReferenceTable,
): Uint8Array {
  const baseGroup = baseArchive5Table.byId.get(entry.groupId);
  if (baseGroup === undefined) {
    throw new Error(`Map patch ${entry.name} references unknown Archive 5 group ${entry.groupId}`);
  }
  if (baseGroup.nameHash !== undefined && baseGroup.nameHash !== nameHash(entry.name)) {
    throw new Error(`Map patch ${entry.name} nameHash mismatch for group ${entry.groupId}`);
  }
  const filePath = path.join(resolvedDir, entry.file);
  if (!fs.existsSync(filePath)) {
    throw new Error(`Missing map patch container: ${filePath}`);
  }
  const rawBuf = fs.readFileSync(filePath);
  const rawBytes = new Uint8Array(rawBuf.buffer, rawBuf.byteOffset, rawBuf.byteLength);
  const actualSha = createHash("sha256").update(rawBytes).digest("hex");
  if (actualSha !== entry.sha256) {
    throw new Error(
      `SHA-256 mismatch for ${entry.file}: expected ${entry.sha256}, got ${actualSha}`,
    );
  }
  const expectedCrc = toSignedInt32(entry.patchedCrc);
  const actualCrc = toSignedInt32(crc32(wireContainer(rawBytes)));
  if (actualCrc !== expectedCrc) {
    throw new Error(`CRC-32 mismatch for ${entry.file}: expected ${expectedCrc}, got ${actualCrc}`);
  }
  return rawBytes;
}

/** Loads, cryptographically verifies, and synthesizes an in-memory Archive 5 map-patch overlay. */
export function loadMapPatchOverlay(
  mapPatchesDir: string,
  baseArchive5Table: ReferenceTable,
): LoadedMapPatchOverlay {
  const resolvedDir = path.resolve(mapPatchesDir);
  const manifestPath = path.join(resolvedDir, MANIFEST_FILENAME);
  if (!fs.existsSync(manifestPath)) {
    throw new Error(`Missing map-patches manifest: ${manifestPath}`);
  }
  const manifest = parseManifest(manifestPath);
  const groupOverrides = new Map<number, Uint8Array>();
  const patchedMapSquares = new Set<number>();
  const patchesByGroupId = new Map<number, MapPatchEntry>();

  for (const entry of manifest.patches) {
    if (patchesByGroupId.has(entry.groupId) || patchedMapSquares.has(entry.mapsquare)) {
      throw new Error(`Duplicate map patch entry for ${entry.name} (group ${entry.groupId})`);
    }
    groupOverrides.set(
      entry.groupId,
      verifyAndLoadPatchFile(resolvedDir, entry, baseArchive5Table),
    );
    patchedMapSquares.add(entry.mapsquare);
    patchesByGroupId.set(entry.groupId, entry);
  }

  const patchedArchive5Table = buildPatchedArchive5Table(
    baseArchive5Table,
    manifest.patchedArchive5Version,
    patchesByGroupId,
  );
  const patchedArchive5Container = encodeGzipContainer(encodeReferenceTable(patchedArchive5Table));
  return {
    dir: resolvedDir,
    manifest,
    groupOverrides,
    patchedMapSquares,
    patchedArchive5Container,
    patchedArchive5Table,
  };
}
