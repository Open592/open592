import type { SymbolCategory, SymbolRegistry } from "@open592/engine";

import type { ReferenceTable } from "./referenceTable.ts";

/** Minimal archive reference-table reader satisfied by {@link CacheStore}. */
export interface CacheReferenceTableReader {
  /** Returns the parsed JS5 reference table for {@code archive}, or {@code undefined} if absent. */
  getReferenceTable(archive: number): ReferenceTable | undefined;
}

/** Options controlling how {@link validateSymbolsAgainstCache} handles absent archives. */
export interface SymbolValidationOptions {
  /** Skip categories whose archive table is absent (useful for partial synthetic test caches). */
  readonly skipMissingArchives?: boolean;
}

interface DirectArchiveSpec {
  readonly archive: number;
  readonly kind: "direct_group";
}

interface FixedGroupArchiveSpec {
  readonly archive: number;
  readonly kind: "fixed_group";
  readonly fixedGroupId: number;
}

interface BitPackedArchiveSpec {
  readonly archive: number;
  readonly kind: "bit_packed";
  readonly shift: number;
}

type ArchivePackingSpec = DirectArchiveSpec | FixedGroupArchiveSpec | BitPackedArchiveSpec;

const ARCHIVE_SPECS: Readonly<Record<SymbolCategory, ArchivePackingSpec>> = {
  sound: { archive: 4, kind: "direct_group" },
  interface: { archive: 3, kind: "direct_group" },
  varp: { archive: 2, kind: "fixed_group", fixedGroupId: 16 },
  loc: { archive: 16, kind: "bit_packed", shift: 8 },
  npc: { archive: 18, kind: "bit_packed", shift: 7 },
  item: { archive: 19, kind: "bit_packed", shift: 8 },
  anim: { archive: 20, kind: "bit_packed", shift: 7 },
  spotanim: { archive: 21, kind: "bit_packed", shift: 8 },
  varbit: { archive: 22, kind: "bit_packed", shift: 10 },
};

const ALL_SYMBOL_CATEGORIES: readonly SymbolCategory[] = [
  "anim",
  "spotanim",
  "sound",
  "interface",
  "varp",
  "varbit",
  "item",
  "loc",
  "npc",
];

/** Single missing cache definition reported by {@link validateSymbolsAgainstCache}. */
export interface MissingCacheSymbol {
  /** Symbol category ({@code anim}, {@code spotanim}, {@code sound}, etc.). */
  readonly category: SymbolCategory;
  /** Registered symbolic name from {@code data/ids/*.yaml}. */
  readonly name: string;
  /** Numeric cache definition ID that was not found in the archive reference table. */
  readonly id: number;
  /** Revision-592 JS5 archive ID inspected. */
  readonly archive: number;
}

/** Validation summary returned by {@link validateSymbolsAgainstCache}. */
export interface SymbolValidationReport {
  /** Total number of registered symbols checked across present archives. */
  readonly checkedCount: number;
  /** Distinct archive IDs skipped because {@code skipMissingArchives} was enabled and their table was absent. */
  readonly skippedArchives: readonly number[];
  /** List of symbols whose numeric ID does not exist in the revision-592 cache. */
  readonly missing: readonly MissingCacheSymbol[];
}

function entryExistsInTable(table: ReferenceTable, spec: ArchivePackingSpec, id: number): boolean {
  if (spec.kind === "direct_group") {
    return table.byId.has(id);
  }
  if (spec.kind === "fixed_group") {
    const group = table.byId.get(spec.fixedGroupId);
    return group?.fileIds.includes(id) === true;
  }
  const groupId = id >>> spec.shift;
  const fileId = id & ((1 << spec.shift) - 1);
  const group = table.byId.get(groupId);
  return group?.fileIds.includes(fileId) === true;
}

/** Verifies every registered symbol in {@code symbols} against {@code cacheStore} JS5 reference tables. */
export function validateSymbolsAgainstCache(
  symbols: SymbolRegistry,
  cacheStore: CacheReferenceTableReader,
  options: SymbolValidationOptions = {},
): SymbolValidationReport {
  let checkedCount = 0;
  const skipped = new Set<number>();
  const missing: MissingCacheSymbol[] = [];
  for (const category of ALL_SYMBOL_CATEGORIES) {
    const entries = symbols.entries(category);
    if (entries.length === 0) {
      continue;
    }
    const spec = ARCHIVE_SPECS[category];
    const table = cacheStore.getReferenceTable(spec.archive);
    if (table === undefined) {
      if (options.skipMissingArchives === true) {
        skipped.add(spec.archive);
        continue;
      }
      for (const [name, id] of entries) {
        checkedCount += 1;
        missing.push({ category, name, id, archive: spec.archive });
      }
      continue;
    }
    for (const [name, id] of entries) {
      checkedCount += 1;
      if (!entryExistsInTable(table, spec, id)) {
        missing.push({ category, name, id, archive: spec.archive });
      }
    }
  }
  return { checkedCount, skippedArchives: [...skipped], missing };
}

/** Throws an error if any symbol in {@code symbols} is absent from {@code cacheStore}, returning checked count. */
export function assertSymbolsValidInCache(
  symbols: SymbolRegistry,
  cacheStore: CacheReferenceTableReader,
  options: SymbolValidationOptions = {},
): number {
  const report = validateSymbolsAgainstCache(symbols, cacheStore, options);
  if (report.missing.length > 0) {
    const details = report.missing
      .map((entry) => `${entry.category}:${entry.name}=${entry.id} (archive ${entry.archive})`)
      .join(", ");
    throw new Error(`Invalid cache symbol ID(s) detected: ${details}`);
  }
  return report.checkedCount;
}
