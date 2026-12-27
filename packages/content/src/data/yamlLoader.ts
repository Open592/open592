import fs from "node:fs";
import path from "node:path";
import { parseDocument } from "yaml";

import { MAX_WORLD_COORD, MAX_WORLD_PLANE, SymbolRegistry, createCoord } from "@open592/engine";
import type { Coord, SymbolCategory } from "@open592/engine";

const SYMBOL_KEY_PATTERN = /^[a-z][a-z0-9_]*$/u;

const ID_REGISTRY_FILES: readonly (readonly [SymbolCategory, string])[] = [
  ["anim", "anims.yaml"],
  ["spotanim", "spotanims.yaml"],
  ["sound", "sounds.yaml"],
  ["interface", "interfaces.yaml"],
  ["varp", "varps.yaml"],
  ["varbit", "varbits.yaml"],
  ["item", "items.yaml"],
  ["loc", "locs.yaml"],
  ["npc", "npcs.yaml"],
];

/** Single canonical named world location loaded from {@code data/locations.yaml}. */
export interface NamedLocationEntry {
  /** Canonical lowercase snake_case location name. */
  readonly name: string;
  /** World destination coordinate. */
  readonly coord: Coord;
  /** Optional shorthand aliases (e.g. {@code "ge"} for {@code "grand_exchange"}). */
  readonly aliases: readonly string[];
}

/** Deterministic lookup registry of named world landmarks and shorthand aliases. */
export class LocationRegistry {
  readonly #canonical: NamedLocationEntry[] = [];
  readonly #byName = new Map<string, Coord>();

  /** Registers a canonical location and any aliases, throwing on duplicate names. */
  register(entry: NamedLocationEntry): this {
    const canonical = entry.name.trim().toLowerCase();
    if (!SYMBOL_KEY_PATTERN.test(canonical)) {
      throw new Error(`Invalid location name '${entry.name}'.`);
    }
    if (this.#byName.has(canonical)) {
      throw new Error(`Duplicate location name '${canonical}'.`);
    }
    const coord = createCoord(entry.coord.x, entry.coord.z, entry.coord.plane);
    const aliases: string[] = [];
    this.#byName.set(canonical, coord);
    for (const rawAlias of entry.aliases) {
      const alias = rawAlias.trim().toLowerCase();
      if (!SYMBOL_KEY_PATTERN.test(alias)) {
        throw new Error(`Invalid location alias '${rawAlias}' on '${canonical}'.`);
      }
      if (this.#byName.has(alias)) {
        throw new Error(`Duplicate location alias '${alias}' on '${canonical}'.`);
      }
      this.#byName.set(alias, coord);
      aliases.push(alias);
    }
    this.#canonical.push({ name: canonical, coord, aliases });
    return this;
  }

  /** Resolves a case-insensitive canonical name or alias to its {@link Coord}. */
  resolve(raw: string | undefined): Coord | undefined {
    if (raw === undefined) {
      return undefined;
    }
    return this.#byName.get(raw.trim().toLowerCase());
  }

  /** Returns all canonical landmark names in declaration order. */
  canonicalNames(): readonly string[] {
    return this.#canonical.map((entry) => entry.name);
  }

  /** Returns all canonical landmark definitions in declaration order. */
  list(): readonly NamedLocationEntry[] {
    return this.#canonical;
  }

  /** Returns the complete lookup map (canonical names plus aliases) to coordinates. */
  allEntries(): ReadonlyMap<string, Coord> {
    return this.#byName;
  }
}

/** Combined symbolic cache IDs and named world locations loaded from {@code data/}. */
export interface LoadedContentData {
  /** Populated bidirectional cache symbol registry. */
  readonly symbols: SymbolRegistry;
  /** Populated named landmark and alias registry. */
  readonly locations: LocationRegistry;
}

function isPlainRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function parseStrictYamlDocument(source: string, label: string): unknown {
  const doc = parseDocument(source, { schema: "core", uniqueKeys: true });
  if (doc.errors.length > 0) {
    const first = doc.errors[0];
    throw new Error(`Invalid YAML 1.2 in ${label}: ${first?.message ?? "syntax error"}`);
  }
  return doc.toJS();
}

/** Parses a strict YAML 1.2 flat {@code name: integerId} registry document. */
export function parseIdRegistryYaml(source: string, label: string): ReadonlyMap<string, number> {
  const parsed = parseStrictYamlDocument(source, label);
  if (parsed === null || parsed === undefined) {
    return new Map();
  }
  if (!isPlainRecord(parsed)) {
    throw new Error(`Expected top-level YAML mapping in ${label}.`);
  }
  const out = new Map<string, number>();
  for (const [key, rawId] of Object.entries(parsed)) {
    if (!SYMBOL_KEY_PATTERN.test(key)) {
      throw new Error(`Invalid symbol key '${key}' in ${label}; expected lowercase snake_case.`);
    }
    if (typeof rawId !== "number" || !Number.isInteger(rawId) || rawId < 0) {
      throw new TypeError(`Symbol '${key}' in ${label} must map to a non-negative integer ID.`);
    }
    out.set(key, rawId);
  }
  return out;
}

/** Parses a strict YAML 1.2 {@code data/locations.yaml} document into a {@link LocationRegistry}. */
export function parseLocationsYaml(source: string, label: string): LocationRegistry {
  const parsed = parseStrictYamlDocument(source, label);
  const registry = new LocationRegistry();
  if (parsed === null || parsed === undefined) {
    return registry;
  }
  if (!isPlainRecord(parsed)) {
    throw new Error(`Expected top-level YAML mapping in ${label}.`);
  }
  for (const [name, rawEntry] of Object.entries(parsed)) {
    if (!isPlainRecord(rawEntry)) {
      throw new Error(`Location '${name}' in ${label} must be a mapping with x and z fields.`);
    }
    const x = rawEntry["x"];
    const z = rawEntry["z"];
    const plane = rawEntry["plane"] ?? 0;
    const rawAliases = rawEntry["aliases"] ?? [];
    if (
      typeof x !== "number" ||
      !Number.isInteger(x) ||
      x < 0 ||
      x > MAX_WORLD_COORD ||
      typeof z !== "number" ||
      !Number.isInteger(z) ||
      z < 0 ||
      z > MAX_WORLD_COORD ||
      typeof plane !== "number" ||
      !Number.isInteger(plane) ||
      plane < 0 ||
      plane > MAX_WORLD_PLANE
    ) {
      throw new RangeError(`Location '${name}' in ${label} has invalid x/z/plane coordinates.`);
    }
    if (!Array.isArray(rawAliases) || !rawAliases.every((item) => typeof item === "string")) {
      throw new TypeError(`Location '${name}' aliases in ${label} must be a string list.`);
    }
    registry.register({ name, coord: { x, z, plane }, aliases: rawAliases });
  }
  return registry;
}

/** Resolves the repository root {@code data/} directory across both source and compiled paths. */
export function resolveDefaultDataDir(): string {
  const candidate = path.resolve(import.meta.dirname, "..", "..", "..", "..", "data");
  if (fs.existsSync(candidate)) {
    return candidate;
  }
  throw new Error(`Unable to locate Open592 data/ directory at ${candidate}.`);
}

/** Loads every present {@code data/ids/*.yaml} table into {@code symbols} (skipping already-registered names). */
export function populateSymbolsFromDataDir(
  symbols: SymbolRegistry,
  dataDir: string = resolveDefaultDataDir(),
): SymbolRegistry {
  const idsDir = path.join(dataDir, "ids");
  for (const [category, filename] of ID_REGISTRY_FILES) {
    const filePath = path.join(idsDir, filename);
    if (!fs.existsSync(filePath)) {
      continue;
    }
    const entries = parseIdRegistryYaml(fs.readFileSync(filePath, "utf8"), filePath);
    for (const [name, id] of entries) {
      if (symbols.findId(category, name) === undefined) {
        symbols.register(category, name, id);
      }
    }
  }
  return symbols;
}

/** Loads {@code data/locations.yaml} from {@code dataDir} into a {@link LocationRegistry}. */
export function loadLocationsFromDataDir(
  dataDir: string = resolveDefaultDataDir(),
): LocationRegistry {
  const filePath = path.join(dataDir, "locations.yaml");
  if (!fs.existsSync(filePath)) {
    return new LocationRegistry();
  }
  return parseLocationsYaml(fs.readFileSync(filePath, "utf8"), filePath);
}

/** Loads all symbolic ID registries and named world locations from {@code dataDir}. */
export function loadContentData(dataDir: string = resolveDefaultDataDir()): LoadedContentData {
  const symbols = populateSymbolsFromDataDir(new SymbolRegistry(), dataDir);
  const locations = loadLocationsFromDataDir(dataDir);
  return { symbols, locations };
}
