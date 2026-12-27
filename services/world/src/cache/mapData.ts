import fs from "node:fs";

import { PacketBuffer, isZeroXteaKey, xteaDecryptContainer } from "@open592/protocol";
import type { XteaKey } from "@open592/protocol";

import type { CacheStore } from "./cacheStore.ts";
import { decompressContainer } from "./container.ts";
import { findGroupByName } from "./referenceTable.ts";

const MAP_ARCHIVE_ID = 5;
const MAP_LEVELS = 4;
const MAP_SIZE = 64;

/** Decoded terrain render-flag grid for one 64x64 map square across 4 planes. */
export interface TerrainSquare {
  /** Flat {@code 4 * 64 * 64} array indexed by {@code ((plane * 64) + x) * 64 + z}. */
  readonly flags: Uint8Array;
}

/** Single scenery object placement decoded from an {@code l<x>_<z>} map group. */
export interface PlacedLoc {
  /** Archive 16 location definition id. */
  readonly id: number;
  /** Plane index (0..3). */
  readonly level: number;
  /** Local X coordinate within the map square (0..63). */
  readonly x: number;
  /** Local Z coordinate within the map square (0..63). */
  readonly z: number;
  /** Attachment shape (0..22). */
  readonly shape: number;
  /** Quarter-turn rotation (0..3). */
  readonly rotation: number;
}

/** Packs map square coordinates {@code (mapX, mapZ)} into the 16-bit region id. */
export function mapSquareKey(mapX: number, mapZ: number): number {
  return ((mapX & 0xff) << 8) | (mapZ & 0xff);
}

function readTileFlags(
  data: Uint8Array,
  startPos: number,
): { readonly flag: number; readonly nextPos: number } {
  let pos = startPos;
  let flag = 0;
  const len = data.length;
  while (pos < len) {
    const op = data[pos] ?? 0;
    pos += 1;
    if (op === 0) {
      break;
    }
    if (op === 1) {
      pos = Math.min(len, pos + 1);
      break;
    }
    if (op <= 49) {
      pos = Math.min(len, pos + 1);
    } else if (op <= 81) {
      flag = op - 49;
    }
  }
  return { flag, nextPos: pos };
}

/** Decodes tile render flags from a decompressed {@code m<x>_<z>} terrain group. */
export function decodeTerrainFlags(data: Uint8Array): TerrainSquare {
  const flags = new Uint8Array(MAP_LEVELS * MAP_SIZE * MAP_SIZE);
  let pos = 0;

  for (let level = 0; level < MAP_LEVELS; level += 1) {
    for (let x = 0; x < MAP_SIZE; x += 1) {
      for (let z = 0; z < MAP_SIZE; z += 1) {
        const result = readTileFlags(data, pos);
        flags[(level * MAP_SIZE + x) * MAP_SIZE + z] = result.flag;
        pos = result.nextPos;
      }
    }
  }

  return { flags };
}

function readSmartsExtend(buf: PacketBuffer): number {
  let total = 0;
  let value = buf.gSmart1Or2();
  while (value === 32_767 && buf.remaining > 0) {
    total += 32_767;
    value = buf.gSmart1Or2();
  }
  return total + value;
}

/** Decodes placed scenery objects from a decrypted, decompressed {@code l<x>_<z>} group. */
export function decodePlacedLocs(data: Uint8Array): PlacedLoc[] {
  const buf = new PacketBuffer(data);
  const locs: PlacedLoc[] = [];
  let locId = -1;

  while (buf.remaining > 0) {
    const idDelta = readSmartsExtend(buf);
    if (idDelta === 0) {
      break;
    }
    locId += idDelta;
    let packedPos = 0;
    while (buf.remaining > 0) {
      const posDelta = buf.gSmart1Or2();
      if (posDelta === 0) {
        break;
      }
      packedPos += posDelta - 1;
      if (buf.remaining === 0) {
        break;
      }
      const attrs = buf.g1();
      locs.push({
        id: locId,
        level: (packedPos >>> 12) & 0x3,
        x: (packedPos >>> 6) & 0x3f,
        z: packedPos & 0x3f,
        shape: attrs >>> 2,
        rotation: attrs & 0x3,
      });
    }
  }

  return locs;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function parseXteaKey(raw: unknown): XteaKey | undefined {
  if (!Array.isArray(raw) || raw.length !== 4) {
    return undefined;
  }
  const w0: unknown = raw[0];
  const w1: unknown = raw[1];
  const w2: unknown = raw[2];
  const w3: unknown = raw[3];
  if (
    typeof w0 !== "number" ||
    typeof w1 !== "number" ||
    typeof w2 !== "number" ||
    typeof w3 !== "number"
  ) {
    return undefined;
  }
  return [w0 >>> 0, w1 >>> 0, w2 >>> 0, w3 >>> 0];
}

/** Loads XTEA keys keyed by {@code (mapX << 8) | mapZ} from an OpenRS2-format {@code keys.json}. */
export function loadXteaKeysFromFile(filePath: string): ReadonlyMap<number, XteaKey> {
  const keys = new Map<number, XteaKey>();
  if (!fs.existsSync(filePath)) {
    return keys;
  }
  const parsed: unknown = JSON.parse(fs.readFileSync(filePath, "utf8"));
  if (!Array.isArray(parsed)) {
    return keys;
  }
  for (const item of parsed) {
    if (!isRecord(item)) {
      continue;
    }
    const mapsquare = item["mapsquare"];
    const key = parseXteaKey(item["key"]);
    if (typeof mapsquare === "number" && key !== undefined) {
      keys.set(mapsquare, key);
    }
  }
  return keys;
}

/** Lazily decodes and caches Archive 5 terrain flags and XTEA-decrypted scenery placements. */
export class MapSquareStore {
  readonly #store: CacheStore;
  readonly #keys: ReadonlyMap<number, XteaKey>;
  readonly #terrainCache = new Map<number, TerrainSquare | undefined>();
  readonly #locsCache = new Map<number, readonly PlacedLoc[] | undefined>();

  /** Creates a cached map-square decoder backed by {@code store} and {@code keys}. */
  constructor(store: CacheStore, keys: ReadonlyMap<number, XteaKey>) {
    this.#store = store;
    this.#keys = keys;
  }

  /** Returns decoded terrain flags for {@code (mapX, mapZ)}, or {@code undefined} if absent. */
  getTerrain(mapX: number, mapZ: number): TerrainSquare | undefined {
    const key = mapSquareKey(mapX, mapZ);
    if (this.#terrainCache.has(key)) {
      return this.#terrainCache.get(key);
    }
    let result: TerrainSquare | undefined;
    const table = this.#store.getReferenceTable(MAP_ARCHIVE_ID);
    const entry = table === undefined ? undefined : findGroupByName(table, `m${mapX}_${mapZ}`);
    if (entry !== undefined) {
      const raw = this.#store.readRawGroup(MAP_ARCHIVE_ID, entry.groupId);
      if (raw !== undefined) {
        try {
          const decoded = decompressContainer(raw);
          result = decodeTerrainFlags(decoded.payload);
        } catch {
          result = undefined;
        }
      }
    }
    this.#terrainCache.set(key, result);
    return result;
  }

  /** Returns placed locs for {@code (mapX, mapZ)}, decrypting via XTEA when keyed. */
  getLocs(mapX: number, mapZ: number): readonly PlacedLoc[] | undefined {
    const key = mapSquareKey(mapX, mapZ);
    if (this.#locsCache.has(key)) {
      return this.#locsCache.get(key);
    }
    let result: readonly PlacedLoc[] | undefined;
    const table = this.#store.getReferenceTable(MAP_ARCHIVE_ID);
    const entry = table === undefined ? undefined : findGroupByName(table, `l${mapX}_${mapZ}`);
    if (entry !== undefined) {
      let raw = this.#store.readRawGroup(MAP_ARCHIVE_ID, entry.groupId);
      if (raw !== undefined) {
        const xtea = this.#store.patchedMapSquares.has(key) ? undefined : this.#keys.get(key);
        if (xtea !== undefined && !isZeroXteaKey(xtea)) {
          raw = xteaDecryptContainer(raw, xtea);
        }
        try {
          const decoded = decompressContainer(raw);
          result = decodePlacedLocs(decoded.payload);
        } catch {
          result = undefined;
        }
      }
    }
    this.#locsCache.set(key, result);
    return result;
  }
}
