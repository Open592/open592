import type { LocClipDefinition, LocDefinitionStore } from "../cache/locDefinitions.ts";
import type { MapSquareStore, PlacedLoc, TerrainSquare } from "../cache/mapData.ts";
import { CLIP_FLAGS, createFreshClipGrid, wallEdgesFor } from "./clipFlags.ts";

const SQUARE_SIZE = 64;
const PLANE_COUNT = 4;

/** Four-plane collision map matching {@code Class213} for a single revision-592 scene build area. */
export class ClipMap {
  /** Absolute world X origin of the scene build area. */
  readonly baseX: number;
  /** Absolute world Z origin of the scene build area. */
  readonly baseZ: number;
  /** Width and height of the scene build area in tiles (typically 104). */
  readonly size: number;
  /** Allocated grid dimension including before/after fringe margins. */
  readonly dim: number;
  readonly #planes: readonly Int32Array[];

  /** Builds a collision map from cached map squares, or an open blank area when {@code squares} is omitted. */
  constructor(
    baseX: number,
    baseZ: number,
    size: number,
    squares?: MapSquareStore,
    defs?: LocDefinitionStore,
  ) {
    this.baseX = baseX;
    this.baseZ = baseZ;
    this.size = size;
    this.dim = size + CLIP_FLAGS.GRID_MARGIN_BEFORE + CLIP_FLAGS.GRID_MARGIN_AFTER;
    this.#planes = [
      createFreshClipGrid(this.dim),
      createFreshClipGrid(this.dim),
      createFreshClipGrid(this.dim),
      createFreshClipGrid(this.dim),
    ];

    if (squares === undefined || defs === undefined) {
      this.#clearWholeScene();
    } else {
      this.#buildFromCache(squares, defs);
    }
  }

  /** Creates an open collision grid (fringe impassable, interior clear) for deterministic tests. */
  static blank(baseX: number, baseZ: number, size = 104): ClipMap {
    return new ClipMap(baseX, baseZ, size);
  }

  /** Returns the raw 32-bit flag word at absolute {@code (plane, x, z)}, or {@code -1} outside the grid. */
  flags(plane: number, x: number, z: number): number {
    const grid = this.#planes[plane];
    const index = this.#index(x, z);
    if (grid === undefined || index === -1) {
      return CLIP_FLAGS.FRINGE;
    }
    return grid[index] ?? CLIP_FLAGS.FRINGE;
  }

  /** Returns true when nothing can stand on {@code (plane, x, z)}. */
  isBlocked(plane: number, x: number, z: number): boolean {
    const mask = CLIP_FLAGS.BLOCKED_TILE | CLIP_FLAGS.FLOOR_DECORATION | CLIP_FLAGS.OCCUPIED;
    return (this.flags(plane, x, z) & mask) !== 0;
  }

  /** Marks an absolute tile as blocked terrain ({@code BLOCKED_TILE}). */
  blockTile(plane: number, x: number, z: number): void {
    const grid = this.#planes[plane];
    const index = this.#index(x, z);
    if (grid !== undefined && index !== -1) {
      grid[index] = (grid[index] ?? 0) | CLIP_FLAGS.BLOCKED_TILE;
    }
  }

  /** Applies a scenery object's clipping flags to {@code plane} at absolute {@code (x, z)}. */
  placeLoc(
    plane: number,
    shape: number,
    rotation: number,
    x: number,
    z: number,
    def: LocClipDefinition,
  ): void {
    const grid = this.#planes[plane];
    if (grid === undefined || def.clipType === 0) {
      return;
    }
    if (shape >= 0 && shape <= 3) {
      for (const edge of wallEdgesFor(shape, rotation)) {
        this.#applyEdge(grid, x, z, edge.nearBits, def.blockProjectile, def.blockRoute);
        this.#applyEdge(
          grid,
          x + edge.dx,
          z + edge.dz,
          edge.farBits,
          def.blockProjectile,
          def.blockRoute,
        );
      }
      return;
    }
    if (shape === 9 || shape === 10 || shape === 11 || (shape >= 12 && shape <= 21)) {
      const oddRotation = (rotation & 1) === 1;
      const width = oddRotation ? def.length : def.width;
      const length = oddRotation ? def.width : def.length;
      this.#applyObject(grid, x, z, width, length, def.blockProjectile, def.blockRoute);
      return;
    }
    if (shape === 22 && def.clipType === 1) {
      const index = this.#index(x, z);
      if (index !== -1) {
        grid[index] = (grid[index] ?? 0) | CLIP_FLAGS.FLOOR_DECORATION;
      }
    }
  }

  #index(x: number, z: number): number {
    const ix = x - this.baseX + CLIP_FLAGS.GRID_MARGIN_BEFORE;
    const iz = z - this.baseZ + CLIP_FLAGS.GRID_MARGIN_BEFORE;
    if (ix < 0 || iz < 0 || ix >= this.dim || iz >= this.dim) {
      return -1;
    }
    return ix * this.dim + iz;
  }

  #clearWholeScene(): void {
    for (const grid of this.#planes) {
      for (let x = this.baseX; x < this.baseX + this.size; x += 1) {
        const start = this.#index(x, this.baseZ);
        if (start === -1) {
          continue;
        }
        for (let offset = 0; offset < this.size; offset += 1) {
          grid[start + offset] = (grid[start + offset] ?? 0) & ~CLIP_FLAGS.BLOCKED_TILE;
        }
      }
    }
  }

  #clearSquare(mapX: number, mapZ: number): void {
    const firstX = Math.max(mapX * SQUARE_SIZE, this.baseX);
    const lastX = Math.min(mapX * SQUARE_SIZE + SQUARE_SIZE, this.baseX + this.size);
    const firstZ = Math.max(mapZ * SQUARE_SIZE, this.baseZ);
    const lastZ = Math.min(mapZ * SQUARE_SIZE + SQUARE_SIZE, this.baseZ + this.size);
    const span = lastZ - firstZ;
    if (span <= 0) {
      return;
    }
    for (const grid of this.#planes) {
      for (let x = firstX; x < lastX; x += 1) {
        const start = this.#index(x, firstZ);
        if (start === -1) {
          continue;
        }
        for (let offset = 0; offset < span; offset += 1) {
          grid[start + offset] = (grid[start + offset] ?? 0) & ~CLIP_FLAGS.BLOCKED_TILE;
        }
      }
    }
  }

  #buildFromCache(squares: MapSquareStore, defs: LocDefinitionStore): void {
    const firstX = Math.floor(this.baseX / SQUARE_SIZE);
    const lastX = Math.floor((this.baseX + this.size - 1) / SQUARE_SIZE);
    const firstZ = Math.floor(this.baseZ / SQUARE_SIZE);
    const lastZ = Math.floor((this.baseZ + this.size - 1) / SQUARE_SIZE);

    const loaded: Array<{
      readonly mapX: number;
      readonly mapZ: number;
      readonly terrain: TerrainSquare;
    }> = [];
    for (let sx = firstX; sx <= lastX; sx += 1) {
      for (let sz = firstZ; sz <= lastZ; sz += 1) {
        const terrain = squares.getTerrain(sx, sz);
        if (terrain !== undefined) {
          loaded.push({ mapX: sx, mapZ: sz, terrain });
          this.#clearSquare(sx, sz);
        }
      }
    }

    for (const item of loaded) {
      this.#applyTerrain(item.mapX, item.mapZ, item.terrain);
    }
    for (const item of loaded) {
      const locs = squares.getLocs(item.mapX, item.mapZ);
      if (locs !== undefined) {
        this.#applyLocs(item.mapX, item.mapZ, item.terrain, locs, defs);
      }
    }
  }

  #applyTerrain(mapX: number, mapZ: number, terrain: TerrainSquare): void {
    const originX = mapX * SQUARE_SIZE;
    const originZ = mapZ * SQUARE_SIZE;
    const flags = terrain.flags;

    for (let level = 0; level < PLANE_COUNT; level += 1) {
      for (let lx = 0; lx < SQUARE_SIZE; lx += 1) {
        for (let lz = 0; lz < SQUARE_SIZE; lz += 1) {
          const tileFlag = flags[(level * SQUARE_SIZE + lx) * SQUARE_SIZE + lz] ?? 0;
          if ((tileFlag & 0x1) === 0) {
            continue;
          }
          const bridgeFlag = flags[(SQUARE_SIZE + lx) * SQUARE_SIZE + lz] ?? 0;
          const targetPlane = (bridgeFlag & 0x2) === 0 ? level : level - 1;
          if (targetPlane >= 0) {
            this.blockTile(targetPlane, originX + lx, originZ + lz);
          }
        }
      }
    }
  }

  #applyLocs(
    mapX: number,
    mapZ: number,
    terrain: TerrainSquare,
    locs: readonly PlacedLoc[],
    defs: LocDefinitionStore,
  ): void {
    const originX = mapX * SQUARE_SIZE;
    const originZ = mapZ * SQUARE_SIZE;
    for (const loc of locs) {
      const worldX = originX + loc.x;
      const worldZ = originZ + loc.z;
      const localX = worldX - this.baseX;
      const localZ = worldZ - this.baseZ;
      if (localX <= 0 || localX >= this.size - 1 || localZ <= 0 || localZ >= this.size - 1) {
        continue;
      }
      const bridgeFlag = terrain.flags[(SQUARE_SIZE + loc.x) * SQUARE_SIZE + loc.z] ?? 0;
      const plane = (bridgeFlag & 0x2) === 0 ? loc.level : loc.level - 1;
      if (plane >= 0) {
        this.placeLoc(plane, loc.shape, loc.rotation, worldX, worldZ, defs.get(loc.id));
      }
    }
  }

  #applyEdge(
    grid: Int32Array,
    x: number,
    z: number,
    bits: number,
    blockProjectile: boolean,
    blockRoute: boolean,
  ): void {
    const index = this.#index(x, z);
    if (index === -1) {
      return;
    }
    let mask = bits;
    if (blockProjectile) {
      mask |= bits << CLIP_FLAGS.PROJECTILE_SHIFT;
    }
    if (blockRoute) {
      mask |= bits << CLIP_FLAGS.ROUTE_SHIFT;
    }
    grid[index] = (grid[index] ?? 0) | mask;
  }

  #applyObject(
    grid: Int32Array,
    x: number,
    z: number,
    width: number,
    length: number,
    blockProjectile: boolean,
    blockRoute: boolean,
  ): void {
    let mask = CLIP_FLAGS.OCCUPIED;
    if (blockProjectile) {
      mask |= CLIP_FLAGS.OCCUPIED << CLIP_FLAGS.PROJECTILE_SHIFT;
    }
    if (blockRoute) {
      mask |= CLIP_FLAGS.OCCUPIED << CLIP_FLAGS.ROUTE_SHIFT;
    }
    for (let dx = 0; dx < width; dx += 1) {
      for (let dz = 0; dz < length; dz += 1) {
        const index = this.#index(x + dx, z + dz);
        if (index !== -1) {
          grid[index] = (grid[index] ?? 0) | mask;
        }
      }
    }
  }
}
