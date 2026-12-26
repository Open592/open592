/** Cache definition domain supported by {@link SymbolRegistry}. */
export type SymbolCategory =
  | "anim"
  | "spotanim"
  | "sound"
  | "interface"
  | "varp"
  | "varbit"
  | "item"
  | "loc"
  | "npc";

/** Either a human-readable symbolic name registered in {@link SymbolRegistry} or a raw numeric ID. */
export type SymbolRef<TSymbol extends string = string> = TSymbol | number;

/** Deterministic bidirectional mapping between symbolic content names and revision-592 cache IDs. */
export class SymbolRegistry {
  readonly #tables = new Map<SymbolCategory, Map<string, number>>();
  readonly #reverse = new Map<SymbolCategory, Map<number, string>>();

  /** Registers {@code name -> id} under {@code category}, throwing on duplicate symbol names. */
  register(category: SymbolCategory, name: string, id: number): this {
    const normalized = name.trim().toLowerCase();
    if (normalized.length === 0) {
      throw new Error(`Empty symbol name in category '${category}'.`);
    }
    if (!Number.isInteger(id)) {
      throw new TypeError(`Symbol '${category}:${normalized}' must map to an integer ID.`);
    }
    let table = this.#tables.get(category);
    if (table === undefined) {
      table = new Map<string, number>();
      this.#tables.set(category, table);
    }
    if (table.has(normalized)) {
      throw new Error(`Duplicate symbol '${normalized}' in category '${category}'.`);
    }
    table.set(normalized, id);

    let rev = this.#reverse.get(category);
    if (rev === undefined) {
      rev = new Map<number, string>();
      this.#reverse.set(category, rev);
    }
    if (!rev.has(id)) {
      rev.set(id, normalized);
    }
    return this;
  }

  /** Registers an entire {@code Record<string, number>} batch under {@code category}. */
  registerAll(category: SymbolCategory, entries: Readonly<Record<string, number>>): this {
    for (const [name, id] of Object.entries(entries)) {
      this.register(category, name, id);
    }
    return this;
  }

  /** Resolves a symbolic name or passes through a numeric ID, throwing if an unknown symbol is requested. */
  resolve(category: SymbolCategory, ref: SymbolRef): number {
    if (typeof ref === "number") {
      return Math.trunc(ref);
    }
    const normalized = ref.trim().toLowerCase();
    const id = this.#tables.get(category)?.get(normalized);
    if (id === undefined) {
      throw new Error(`Unknown ${category} symbol '${ref}'.`);
    }
    return id;
  }

  /** Looks up a numeric ID by symbol name without throwing, returning {@code undefined} if absent. */
  findId(category: SymbolCategory, name: string): number | undefined {
    return this.#tables.get(category)?.get(name.trim().toLowerCase());
  }

  /** Looks up the canonical symbol name registered for {@code id}, if any. */
  findName(category: SymbolCategory, id: number): string | undefined {
    return this.#reverse.get(category)?.get(id);
  }

  /** Lists all registered {@code [name, id]} entries in {@code category}. */
  entries(category: SymbolCategory): readonly (readonly [string, number])[] {
    const table = this.#tables.get(category);
    return table === undefined ? [] : [...table.entries()];
  }
}
