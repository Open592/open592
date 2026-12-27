import fs from "node:fs";
import path from "node:path";
import { crc32 } from "node:zlib";
import { afterEach, describe, expect, it } from "vitest";

import { PacketBuffer, ZERO_XTEA_KEY } from "@open592/protocol";
import type { XteaKey } from "@open592/protocol";

import { ARCHIVE_COUNT, CacheStore, MASTER_ARCHIVE_ID } from "../src/cache/cacheStore.ts";
import { decompressContainer, nameHash } from "../src/cache/container.ts";
import {
  MapSquareStore,
  decodePlacedLocs,
  loadXteaKeysFromFile,
  mapSquareKey,
} from "../src/cache/mapData.ts";
import { MAP_ARCHIVE_ID, resolveMapPatchesDir } from "../src/cache/mapPatches.ts";
import { encodeReferenceTable, parseReferenceTable } from "../src/cache/referenceTable.ts";
import type { ReferenceTable } from "../src/cache/referenceTable.ts";
import { WorldState } from "../src/world/worldState.ts";
import { createSyntheticArchive5Cache } from "./helpers/syntheticCache.ts";

const tempDirs: string[] = [];

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop();
    if (dir !== undefined) {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  }
});

describe("ReferenceTable encoding, extended smarts, and Archive 5 map-patch overlay", () => {
  it("round-trips protocol 6 reference tables with group and file name hashes", () => {
    const g0 = {
      groupId: 3,
      nameHash: nameHash("m50_50"),
      crc: -123_456_789,
      version: 11,
      fileIds: [0, 2],
      fileNameHashes: [nameHash("a"), nameHash("b")],
    };
    const g1 = {
      groupId: 19,
      nameHash: nameHash("l50_50"),
      crc: 987_654_321,
      version: 4,
      fileIds: [0],
      fileNameHashes: [-1],
    };
    const table: ReferenceTable = {
      protocol: 6,
      version: 888,
      flags: 1,
      groups: [g0, g1],
      byId: new Map([
        [3, g0],
        [19, g1],
      ]),
      byNameHash: new Map([
        [g0.nameHash, g0],
        [g1.nameHash, g1],
      ]),
    };
    const encoded = encodeReferenceTable(table);
    const decoded = parseReferenceTable(encoded);
    expect(decoded.groups).toEqual(table.groups);
    expect(encodeReferenceTable(decoded)).toEqual(encoded);
  });

  it("decodes placed locs with extended 32767-chained smart locId deltas", () => {
    const buf = new PacketBuffer()
      .pSmart1Or2(32_767)
      .pSmart1Or2(42)
      .pSmart1Or2(((1 << 12) | (12 << 6) | 34) + 1)
      .p1((10 << 2) | 3)
      .p1(0)
      .p1(0);
    expect(decodePlacedLocs(buf.toUint8Array())).toEqual([
      { id: 32_808, level: 1, x: 12, z: 34, shape: 10, rotation: 3 },
    ]);
  });

  it("applies verified map patches in memory, synthesizes (255,5)+(255,255), overrides XTEA keys, and rejects tampering", () => {
    const fixture = createSyntheticArchive5Cache();
    tempDirs.push(fixture.rootDir);

    expect(resolveMapPatchesDir(fixture.originalDir, {})).toBe(fixture.patchesDir);
    expect(
      resolveMapPatchesDir(fixture.originalDir, { OPEN592_ORIGINAL_CACHE_ONLY: "1" }),
    ).toBeUndefined();

    const baseStore = new CacheStore(fixture.originalDir);
    try {
      expect(baseStore.mapPatchCount).toBe(0);
      expect(baseStore.getReferenceTable(MAP_ARCHIVE_ID)?.version).toBe(887);
    } finally {
      baseStore.close();
    }

    const patchedStore = new CacheStore(fixture.originalDir, {
      mapPatchesDir: fixture.patchesDir,
    });
    try {
      expect(patchedStore.mapPatchCount).toBe(1);
      expect(patchedStore.patchedMapSquares.has(mapSquareKey(53, 45))).toBe(true);
      expect(patchedStore.readRawGroup(MAP_ARCHIVE_ID, fixture.groupId)).toEqual(
        fixture.patchedBytes,
      );

      const refTable = patchedStore.getReferenceTable(MAP_ARCHIVE_ID);
      expect(refTable?.version).toBe(888);
      expect(refTable?.byId.get(fixture.groupId)?.crc).toBe(fixture.patchedCrc);
      expect(refTable?.byId.get(fixture.groupId)?.version).toBe(8);

      const wireRef5 = patchedStore.readWireGroup(MASTER_ARCHIVE_ID, MAP_ARCHIVE_ID);
      const masterEntry5 = patchedStore.getMasterEntries()[MAP_ARCHIVE_ID];
      expect(masterEntry5?.version).toBe(888);
      expect(masterEntry5?.crc).toBe(crc32(wireRef5 ?? new Uint8Array()) >>> 0);

      const dummyKeys = new Map<number, XteaKey>([[mapSquareKey(53, 45), [1, 2, 3, 4]]]);
      expect(new MapSquareStore(patchedStore, dummyKeys).getLocs(53, 45)).toEqual([
        { id: 100, level: 0, x: 5, z: 9, shape: 10, rotation: 2 },
      ]);

      const world = new WorldState({ xteaKeys: dummyKeys, cacheStore: patchedStore });
      const zoneKeys = world.createScene().keysFor((53 * 64 + 32) >>> 3, (45 * 64 + 32) >>> 3);
      expect(zoneKeys.every((key) => key.every((word, idx) => word === ZERO_XTEA_KEY[idx]))).toBe(
        true,
      );
    } finally {
      patchedStore.close();
    }

    const tampered = new Uint8Array(fixture.patchedBytes);
    tampered[tampered.length - 1] = ((tampered.at(-1) ?? 0) ^ 0xff) & 0xff;
    fs.writeFileSync(path.join(fixture.patchesDir, "l53_45.dat"), tampered);
    expect(
      () => new CacheStore(fixture.originalDir, { mapPatchesDir: fixture.patchesDir }),
    ).toThrow(/SHA-256 mismatch/u);
  });

  it("verifies live open592-nonfree original cache + 73 map patches end-to-end when present", () => {
    const repoRoot = path.resolve(import.meta.dirname, "..", "..", "..");
    const originalDir = path.resolve(repoRoot, "..", "open592-nonfree", "cache", "original");
    const patchesDir = path.resolve(repoRoot, "..", "open592-nonfree", "cache", "map-patches");
    if (
      !fs.existsSync(path.join(originalDir, "main_file_cache.dat2")) ||
      !fs.existsSync(path.join(patchesDir, "manifest.json"))
    ) {
      return;
    }

    const rawStore = new CacheStore(originalDir);
    try {
      for (let archive = 0; archive < ARCHIVE_COUNT; archive += 1) {
        const rawRef = rawStore.readRawGroup(MASTER_ARCHIVE_ID, archive);
        const payload = decompressContainer(rawRef ?? new Uint8Array()).payload;
        expect(encodeReferenceTable(parseReferenceTable(payload))).toEqual(payload);
      }
    } finally {
      rawStore.close();
    }

    const store = new CacheStore(originalDir, { mapPatchesDir: patchesDir });
    try {
      expect(store.mapPatchCount).toBe(73);
      expect(store.patchedMapSquares.size).toBe(73);
      expect(store.getReferenceTable(MAP_ARCHIVE_ID)?.version).toBe(888);
      expect(store.getMasterEntries()[MAP_ARCHIVE_ID]?.version).toBe(888);

      const maps = new MapSquareStore(
        store,
        loadXteaKeysFromFile(path.join(originalDir, "keys.json")),
      );
      expect(maps.getLocs(53, 45)?.length).toBe(3064);
      expect((maps.getLocs(40, 52)?.length ?? 0) > 1000).toBe(true);
      expect((maps.getLocs(57, 54)?.length ?? 0) > 1000).toBe(true);
      expect((maps.getLocs(54, 57)?.length ?? 0) > 500).toBe(true);
      expect(maps.getLocs(31, 48)).toEqual([]);

      const extendedLocs = maps.getLocs(55, 89);
      expect((extendedLocs?.length ?? 0) > 0).toBe(true);
      expect(extendedLocs?.every((loc) => loc.shape >= 0 && loc.shape <= 22)).toBe(true);
    } finally {
      store.close();
    }
  });
});
