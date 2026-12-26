/** Clipping attributes of a scenery location definition decoupled from cache decoding. */
export interface ClipLocDefinition {
  /** Base tile footprint width (X axis at rotation 0). */
  readonly width: number;
  /** Base tile footprint length (Z axis at rotation 0). */
  readonly length: number;
  /** Authoritative clip type ({@code 0} walk-through, {@code 1} floor-deco/normal, {@code 2} solid). */
  readonly clipType: number;
  /** Whether projectiles and line-of-sight are blocked (Tier 2). */
  readonly blockProjectile: boolean;
  /** Whether client route-finding is blocked (Tier 3; cleared by Archive 16 opcode 74). */
  readonly blockRoute: boolean;
}

/** Single scenery placement decoded from a 64x64 map square. */
export interface ClipPlacedLoc {
  /** Archive 16 location definition id. */
  readonly id: number;
  /** Placement shape ({@code 0..22}). */
  readonly shape: number;
  /** Orientation ({@code 0..3}). */
  readonly rotation: number;
  /** Plane index ({@code 0..3}). */
  readonly level: number;
  /** Map-square local X ({@code 0..63}). */
  readonly x: number;
  /** Map-square local Z ({@code 0..63}). */
  readonly z: number;
}

/** Four-plane terrain render flag matrix for a 64x64 map square. */
export interface ClipTerrainSquare {
  /** Flattened {@code 4 * 64 * 64} byte array of terrain flags. */
  readonly flags: Uint8Array;
}

/** Read-only source supplying terrain, scenery placements, and loc clip metadata to {@link ClipMap}. */
export interface ClipMapDataSource {
  /** Loads terrain flags for map square {@code (mapX, mapZ)}, or {@code undefined} if unavailable. */
  getTerrain(mapX: number, mapZ: number): ClipTerrainSquare | undefined;
  /** Loads placed locs for map square {@code (mapX, mapZ)}, or {@code undefined} if unavailable. */
  getLocs(mapX: number, mapZ: number): readonly ClipPlacedLoc[] | undefined;
  /** Looks up clipping metadata for Archive 16 loc {@code id}. */
  getLocDef(id: number): ClipLocDefinition;
}

/** Directional and occupancy flag bits matching {@code Class213}. */
export const CLIP_FLAGS = {
  WALL_NW: 0x1,
  WALL_N: 0x2,
  WALL_NE: 0x4,
  WALL_E: 0x8,
  WALL_SE: 0x10,
  WALL_S: 0x20,
  WALL_SW: 0x40,
  WALL_W: 0x80,
  OCCUPIED: 0x100,
  PROJECTILE_SHIFT: 9,
  ROUTE_SHIFT: 22,
  FLOOR_DECORATION: 0x40000,
  BLOCKED_TILE: 0x200000,
  FRINGE: -1,
  GRID_MARGIN_BEFORE: 1,
  GRID_MARGIN_AFTER: 5,
} as const;

/** Paired near-tile and far-tile wall edge flags written by {@code Class213.method4845}. */
export interface WallEdge {
  /** Directional bit written to the loc's own tile. */
  readonly nearBits: number;
  /** X offset to the adjacent tile sharing the wall edge. */
  readonly dx: number;
  /** Z offset to the adjacent tile sharing the wall edge. */
  readonly dz: number;
  /** Mirrored directional bit written to the adjacent tile. */
  readonly farBits: number;
}

const STRAIGHT_WALLS: readonly WallEdge[] = [
  { nearBits: CLIP_FLAGS.WALL_W, dx: -1, dz: 0, farBits: CLIP_FLAGS.WALL_E },
  { nearBits: CLIP_FLAGS.WALL_N, dx: 0, dz: 1, farBits: CLIP_FLAGS.WALL_S },
  { nearBits: CLIP_FLAGS.WALL_E, dx: 1, dz: 0, farBits: CLIP_FLAGS.WALL_W },
  { nearBits: CLIP_FLAGS.WALL_S, dx: 0, dz: -1, farBits: CLIP_FLAGS.WALL_N },
];

const CORNER_POSTS: readonly WallEdge[] = [
  { nearBits: CLIP_FLAGS.WALL_NW, dx: -1, dz: 1, farBits: CLIP_FLAGS.WALL_SE },
  { nearBits: CLIP_FLAGS.WALL_NE, dx: 1, dz: 1, farBits: CLIP_FLAGS.WALL_SW },
  { nearBits: CLIP_FLAGS.WALL_SE, dx: 1, dz: -1, farBits: CLIP_FLAGS.WALL_NW },
  { nearBits: CLIP_FLAGS.WALL_SW, dx: -1, dz: -1, farBits: CLIP_FLAGS.WALL_NE },
];

/** Returns the paired near/far wall edge flags for wall shapes 0..3 and rotation 0..3. */
export function wallEdgesFor(shape: number, rotation: number): readonly WallEdge[] {
  const rot = rotation & 3;
  if (shape === 0) {
    const edge = STRAIGHT_WALLS[rot];
    return edge === undefined ? [] : [edge];
  }
  if (shape === 1 || shape === 3) {
    const edge = CORNER_POSTS[rot];
    return edge === undefined ? [] : [edge];
  }
  if (shape === 2) {
    const first = STRAIGHT_WALLS[rot];
    const second = STRAIGHT_WALLS[(rot + 1) & 3];
    if (first !== undefined && second !== undefined) {
      return [first, second];
    }
  }
  return [];
}

/** Allocates a fresh {@code Class213} plane grid with blocked interior and {@code -1} fringe. */
export function createFreshClipGrid(dim: number): Int32Array {
  const limit = dim - CLIP_FLAGS.GRID_MARGIN_AFTER;
  const grid = new Int32Array(dim * dim);
  grid.fill(CLIP_FLAGS.BLOCKED_TILE);
  for (let ix = 0; ix < dim; ix += 1) {
    const row = ix * dim;
    if (ix === 0 || ix >= limit) {
      grid.fill(CLIP_FLAGS.FRINGE, row, row + dim);
      continue;
    }
    grid[row] = CLIP_FLAGS.FRINGE;
    grid.fill(CLIP_FLAGS.FRINGE, row + limit, row + dim);
  }
  return grid;
}
