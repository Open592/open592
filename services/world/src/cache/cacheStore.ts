import fs from "node:fs";
import path from "node:path";
import { crc32 } from "node:zlib";

import { PacketBuffer } from "@open592/protocol";

import { decompressContainer, unpackGroupFiles, wireContainer } from "./container.ts";
import { loadMapPatchOverlay, MAP_ARCHIVE_ID } from "./mapPatches.ts";
import { parseReferenceTable } from "./referenceTable.ts";
import type { ReferenceTable } from "./referenceTable.ts";

/** Total number of archives indexed in the revision-592 master index (0..29). */
export const ARCHIVE_COUNT = 30;

/** Special archive identifier storing reference tables and the synthesized master index. */
export const MASTER_ARCHIVE_ID = 255;

const SECTOR_SIZE = 520;
const INDEX_ENTRY_SIZE = 6;
const INDEX_PREFIX = "main_file_cache.idx";

function readU24(buf: Uint8Array, offset: number): number {
  const b0 = buf[offset] ?? 0;
  const b1 = buf[offset + 1] ?? 0;
  const b2 = buf[offset + 2] ?? 0;
  return (b0 << 16) | (b1 << 8) | b2;
}

/** Single archive CRC-32 and version entry in the synthesized master index {@code (255, 255)}. */
export interface MasterIndexEntry {
  /** Archive number (0..29). */
  readonly archive: number;
  /** Unsigned 32-bit CRC-32 of the wire reference table container for {@code (255, archive)}. */
  readonly crc: number;
  /** Unsigned 32-bit version decoded from the reference table. */
  readonly version: number;
}

/** Optional configuration for {@link CacheStore}. */
export interface CacheStoreOptions {
  /** Optional directory containing audited {@code map-patches/manifest.json} and unencrypted {@code l<x>_<z>.dat} containers. */
  readonly mapPatchesDir?: string | undefined;
}

/** Random-access reader for the revision-592 {@code main_file_cache.dat2} + {@code .idx*} store. */
export class CacheStore {
  readonly #cacheDir: string;
  readonly #datFd: number;
  readonly #indexBuffers = new Map<number, Uint8Array>();
  readonly #referenceTables = new Map<number, ReferenceTable>();
  readonly #mapPatchOverrides: ReadonlyMap<number, Uint8Array>;
  readonly #patchedMapSquares: ReadonlySet<number>;
  readonly #archive5TableOverride: Uint8Array | undefined;
  #masterIndex: Uint8Array | undefined;
  #masterEntries: readonly MasterIndexEntry[] | undefined;
  #closed = false;

  /** Opens a revision-592 cache directory containing {@code main_file_cache.dat2} and {@code .idx*} files. */
  constructor(cacheDir: string, options?: CacheStoreOptions) {
    this.#cacheDir = cacheDir;
    const dataPath = path.join(cacheDir, "main_file_cache.dat2");
    if (!fs.existsSync(dataPath)) {
      throw new Error(`Missing main_file_cache.dat2 in ${cacheDir}`);
    }
    this.#datFd = fs.openSync(dataPath, "r");

    for (const entry of fs.readdirSync(cacheDir)) {
      if (!entry.startsWith(INDEX_PREFIX)) {
        continue;
      }
      const suffix = entry.slice(INDEX_PREFIX.length);
      const archiveId = Math.trunc(Number(suffix));
      if (!Number.isInteger(archiveId) || String(archiveId) !== suffix) {
        continue;
      }
      const rawIdx = fs.readFileSync(path.join(cacheDir, entry));
      this.#indexBuffers.set(
        archiveId,
        new Uint8Array(rawIdx.buffer, rawIdx.byteOffset, rawIdx.byteLength),
      );
    }

    if (options?.mapPatchesDir === undefined) {
      this.#mapPatchOverrides = new Map();
      this.#patchedMapSquares = new Set();
    } else {
      try {
        const baseTable = this.getReferenceTable(MAP_ARCHIVE_ID);
        if (baseTable === undefined) {
          throw new Error(`Archive ${MAP_ARCHIVE_ID} reference table missing in ${cacheDir}`);
        }
        const overlay = loadMapPatchOverlay(options.mapPatchesDir, baseTable);
        this.#mapPatchOverrides = overlay.groupOverrides;
        this.#patchedMapSquares = overlay.patchedMapSquares;
        this.#archive5TableOverride = overlay.patchedArchive5Container;
        this.#referenceTables.set(MAP_ARCHIVE_ID, overlay.patchedArchive5Table);
      } catch (error) {
        this.close();
        throw error;
      }
    }
  }

  /** Absolute or configured directory path of the opened cache. */
  get cacheDir(): string {
    return this.#cacheDir;
  }

  /** Packed {@code (mapX << 8) | mapZ} identifiers backed by unencrypted in-memory map patches. */
  get patchedMapSquares(): ReadonlySet<number> {
    return this.#patchedMapSquares;
  }

  /** Total number of Archive 5 map squares supplied by the active in-memory patch overlay. */
  get mapPatchCount(): number {
    return this.#mapPatchOverrides.size;
  }

  /** Sorted list of non-master archive ids present on disk. */
  get archives(): readonly number[] {
    const ids: number[] = [];
    for (const id of this.#indexBuffers.keys()) {
      if (id !== MASTER_ARCHIVE_ID) {
        ids.push(id);
      }
    }
    return ids.toSorted((left, right) => left - right);
  }

  /** Closes the underlying {@code main_file_cache.dat2} file descriptor. */
  close(): void {
    if (!this.#closed) {
      this.#closed = true;
      fs.closeSync(this.#datFd);
    }
  }

  /** Reads raw stored container bytes (including any 2-byte version trailer) for an archive group. */
  readRawGroup(archive: number, group: number): Uint8Array | undefined {
    if (
      archive === MASTER_ARCHIVE_ID &&
      group === MAP_ARCHIVE_ID &&
      this.#archive5TableOverride !== undefined
    ) {
      return this.#archive5TableOverride;
    }
    if (archive === MAP_ARCHIVE_ID) {
      const patched = this.#mapPatchOverrides.get(group);
      if (patched !== undefined) {
        return patched;
      }
    }
    const idx = this.#indexBuffers.get(archive);
    if (idx === undefined) {
      return undefined;
    }
    const entryOffset = group * INDEX_ENTRY_SIZE;
    if (entryOffset < 0 || entryOffset + INDEX_ENTRY_SIZE > idx.length) {
      return undefined;
    }
    const length = readU24(idx, entryOffset);
    let sector = readU24(idx, entryOffset + 3);
    if (length === 0 && sector === 0) {
      return undefined;
    }
    if (sector <= 0) {
      return undefined;
    }

    const extended = group > 0xffff;
    const headerSize = extended ? 10 : 8;
    const payloadSize = SECTOR_SIZE - headerSize;
    const out = new Uint8Array(length);
    const sectorBuf = new Uint8Array(SECTOR_SIZE);
    const sectorView = new DataView(sectorBuf.buffer);

    let written = 0;
    let chunk = 0;
    let remaining = length;

    while (remaining > 0) {
      if (sector === 0) {
        throw new Error(`Sector chain ended early for (${archive}, ${group})`);
      }
      const bytesRead = fs.readSync(this.#datFd, sectorBuf, 0, SECTOR_SIZE, sector * SECTOR_SIZE);
      if (bytesRead < headerSize) {
        throw new Error(`Short sector ${sector} for (${archive}, ${group})`);
      }

      const gotGroup = extended ? sectorView.getUint32(0, false) : sectorView.getUint16(0, false);
      const gotChunk = extended ? sectorView.getUint16(4, false) : sectorView.getUint16(2, false);
      const nextSector = extended ? readU24(sectorBuf, 6) : readU24(sectorBuf, 4);
      const gotArchive = extended ? (sectorBuf[9] ?? 0) : (sectorBuf[7] ?? 0);

      if (gotGroup !== group || gotChunk !== chunk || gotArchive !== archive) {
        throw new Error(
          `Sector ${sector} header mismatch for (${archive}, ${group}) chunk ${chunk}: got (${gotArchive}, ${gotGroup}) chunk ${gotChunk}`,
        );
      }

      const take = Math.min(payloadSize, remaining);
      if (bytesRead < headerSize + take) {
        throw new Error(`Truncated sector ${sector} payload for (${archive}, ${group})`);
      }
      out.set(sectorBuf.subarray(headerSize, headerSize + take), written);
      written += take;
      remaining -= take;
      sector = nextSector;
      chunk += 1;
    }

    return out;
  }

  /** Returns wire-ready JS5 container bytes (version trailer stripped), synthesizing {@code (255, 255)}. */
  readWireGroup(archive: number, group: number): Uint8Array | undefined {
    if (archive === MASTER_ARCHIVE_ID && group === MASTER_ARCHIVE_ID) {
      return this.getMasterIndex();
    }
    const raw = this.readRawGroup(archive, group);
    if (raw === undefined) {
      return undefined;
    }
    return wireContainer(raw);
  }

  /** Parses and caches the reference table for {@code archive} from index 255. */
  getReferenceTable(archive: number): ReferenceTable | undefined {
    const cached = this.#referenceTables.get(archive);
    if (cached !== undefined) {
      return cached;
    }
    const raw = this.readRawGroup(MASTER_ARCHIVE_ID, archive);
    if (raw === undefined) {
      return undefined;
    }
    const decoded = decompressContainer(raw);
    const table = parseReferenceTable(decoded.payload);
    this.#referenceTables.set(archive, table);
    return table;
  }

  /** Reads, decompresses, and unpacks all member files of an archive group. */
  readGroupFiles(archive: number, group: number): Uint8Array[] {
    const raw = this.readRawGroup(archive, group);
    if (raw === undefined) {
      return [];
    }
    const decoded = decompressContainer(raw);
    const table = this.getReferenceTable(archive);
    const entry = table?.byId.get(group);
    const fileCount = entry === undefined ? 1 : Math.max(1, entry.fileIds.length);
    return unpackGroupFiles(decoded.payload, fileCount);
  }

  /** Synthesizes and verifies the master index container {@code (255, 255)} across all 30 archives. */
  getMasterIndex(): Uint8Array {
    if (this.#masterIndex !== undefined) {
      return this.#masterIndex;
    }

    const entries: MasterIndexEntry[] = [];
    const payload = new PacketBuffer(ARCHIVE_COUNT * 8);

    for (let archive = 0; archive < ARCHIVE_COUNT; archive += 1) {
      const raw = this.readRawGroup(MASTER_ARCHIVE_ID, archive);
      if (raw === undefined) {
        entries.push({ archive, crc: 0, version: 0 });
        payload.p4(0).p4(0);
        continue;
      }
      const wire = wireContainer(raw);
      const tableCrc = crc32(wire) >>> 0;
      const table = this.getReferenceTable(archive);
      const tableVersion = (table?.version ?? 0) >>> 0;
      entries.push({ archive, crc: tableCrc, version: tableVersion });
      payload.p4(tableCrc).p4(tableVersion);
    }

    const payloadBytes = payload.toUint8Array();
    const container = new PacketBuffer(5 + payloadBytes.length);
    container.p1(0).p4(payloadBytes.length).pbytes(payloadBytes);
    this.#masterEntries = entries;
    this.#masterIndex = container.toUint8Array();
    return this.#masterIndex;
  }

  /** Returns the verified archive CRC-32 and version entries backing {@link getMasterIndex}. */
  getMasterEntries(): readonly MasterIndexEntry[] {
    if (this.#masterEntries === undefined) {
      this.getMasterIndex();
    }
    return this.#masterEntries ?? [];
  }
}
