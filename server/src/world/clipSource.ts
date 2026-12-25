import type { XteaKey } from "@open592/protocol";

import type { CacheStore } from "../cache/cacheStore.ts";
import { LocDefinitionStore } from "../cache/locDefinitions.ts";
import type { LocClipDefinition } from "../cache/locDefinitions.ts";
import { MapSquareStore } from "../cache/mapData.ts";
import { ClipMap } from "./collisionMap.ts";

/** Shared cache-backed factory producing scene-scoped {@link ClipMap} instances. */
export class ClipSource {
  readonly #squares: MapSquareStore;
  readonly #defs: LocDefinitionStore;

  /** Initializes shared terrain, loc placement, and loc definition caches. */
  constructor(store: CacheStore, keys: ReadonlyMap<number, XteaKey>) {
    this.#squares = new MapSquareStore(store, keys);
    this.#defs = new LocDefinitionStore(store);
  }

  /** Builds a collision map covering {@code [baseX..baseX+size, baseZ..baseZ+size]}. */
  build(baseX: number, baseZ: number, size: number): ClipMap {
    return new ClipMap(baseX, baseZ, size, this.#squares, this.#defs);
  }

  /** Looks up an Archive 16 loc clipping definition by id. */
  getLocDefinition(locId: number): LocClipDefinition {
    return this.#defs.get(locId);
  }
}
