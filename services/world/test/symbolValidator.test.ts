import fs from "node:fs";
import path from "node:path";
import { describe, expect, it } from "vitest";

import { loadContentData } from "@open592/content";
import { SymbolRegistry } from "@open592/engine";

import { CacheStore } from "../src/cache/cacheStore.ts";
import type { GroupEntry, ReferenceTable } from "../src/cache/referenceTable.ts";
import {
  assertSymbolsValidInCache,
  validateSymbolsAgainstCache,
} from "../src/cache/symbolValidator.ts";
import type { CacheReferenceTableReader } from "../src/cache/symbolValidator.ts";

function makeRefTable(groups: readonly (readonly [number, readonly number[]])[]): ReferenceTable {
  const entries: GroupEntry[] = groups.map(([groupId, fileIds]) => ({
    groupId,
    nameHash: undefined,
    crc: 0,
    version: 1,
    fileIds,
  }));
  return {
    protocol: 6,
    version: 1,
    flags: 0,
    groups: entries,
    byId: new Map(entries.map((entry) => [entry.groupId, entry])),
    byNameHash: new Map(),
  };
}

function makeFakeCacheStore(
  tables: ReadonlyMap<number, ReferenceTable>,
): CacheReferenceTableReader {
  return {
    getReferenceTable(archive: number): ReferenceTable | undefined {
      return tables.get(archive);
    },
  };
}

describe("Cache startup symbol validator (validateSymbolsAgainstCache)", () => {
  it("validates direct-group, fixed-group, and bit-packed cache IDs and reports missing entries", () => {
    const fakeStore = makeFakeCacheStore(
      new Map<number, ReferenceTable>([
        [2, makeRefTable([[16, [173]]])],
        [3, makeRefTable([[548, [0]]])],
        [4, makeRefTable([[200, [0]]])],
        [16, makeRefTable([[36_786 >>> 8, [36_786 & 0xff]]])],
        [18, makeRefTable([[494 >>> 7, [494 & 0x7f]]])],
        [19, makeRefTable([[8007 >>> 8, [8007 & 0xff]]])],
        [20, makeRefTable([[8939 >>> 7, [8939 & 0x7f]]])],
        [21, makeRefTable([[1576 >>> 8, [1576 & 0xff]]])],
        [22, makeRefTable([[4280 >>> 10, [4280 & 0x3ff]]])],
      ]),
    );

    const symbols = new SymbolRegistry()
      .register("varp", "run_mode", 173)
      .register("interface", "fixed_root", 548)
      .register("sound", "teleport_standard", 200)
      .register("loc", "lumbridge_bank_booth", 36_786)
      .register("npc", "banker", 494)
      .register("item", "varrock_teletab", 8007)
      .register("anim", "teleport_standard_depart", 8939)
      .register("spotanim", "teleport_standard_depart", 1576)
      .register("varbit", "sample_varbit", 4280);

    expect(assertSymbolsValidInCache(symbols, fakeStore)).toBe(9);

    symbols.register("anim", "nonexistent_seq", 65_000);
    const report = validateSymbolsAgainstCache(symbols, fakeStore);
    expect(report.checkedCount).toBe(10);
    expect(report.skippedArchives).toEqual([]);
    expect(report.missing).toEqual([
      { category: "anim", name: "nonexistent_seq", id: 65_000, archive: 20 },
    ]);
    expect(() => assertSymbolsValidInCache(symbols, fakeStore)).toThrow(
      /anim:nonexistent_seq=65000 \(archive 20\)/u,
    );

    const partialStore = makeFakeCacheStore(new Map());
    const partial = validateSymbolsAgainstCache(symbols, partialStore, {
      skipMissingArchives: true,
    });
    expect(partial.checkedCount).toBe(0);
    expect(partial.missing).toEqual([]);
    expect(partial.skippedArchives.length).toBeGreaterThan(0);
  });

  it("verifies every symbol in data/ids/*.yaml against the real revision-592 cache when present", () => {
    const repoRoot = path.resolve(import.meta.dirname, "..", "..", "..");
    const candidates = [
      path.resolve(repoRoot, "..", "open592-nonfree", "cache", "original"),
      path.resolve(repoRoot, "..", "file-server", "etc", "cache"),
      path.resolve(repoRoot, "..", "rs2-file-server", "cache"),
    ];
    const cacheDir = candidates.find((dir) =>
      fs.existsSync(path.join(dir, "main_file_cache.dat2")),
    );
    if (cacheDir === undefined) {
      return;
    }
    const { symbols } = loadContentData();
    const store = new CacheStore(cacheDir);
    try {
      const checked = assertSymbolsValidInCache(symbols, store);
      expect(checked).toBeGreaterThanOrEqual(13);
    } finally {
      store.close();
    }
  });
});
