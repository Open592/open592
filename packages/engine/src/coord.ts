/** Maximum absolute X/Z coordinate supported by the 14-bit revision-592 coordinate grid. */
export const MAX_WORLD_COORD = 16_383;

/** Maximum valid height plane index ({@code 0..3}). */
export const MAX_WORLD_PLANE = 3;

/** Immutable absolute world tile coordinate in the revision-592 coordinate system. */
export interface Coord {
  /** Absolute world X coordinate ({@code 0..16383}). */
  readonly x: number;
  /** Absolute world Z coordinate ({@code 0..16383}). */
  readonly z: number;
  /** Height plane ({@code 0..3}). */
  readonly plane: number;
}

/** Decomposed map-square ({@code 64x64}) coordinates matching Jagex's 5-part format. */
export interface MapSquareDecomposition {
  /** Height plane ({@code 0..3}). */
  readonly plane: number;
  /** 64-tile map-square X index ({@code x >>> 6}). */
  readonly mapX: number;
  /** 64-tile map-square Z index ({@code z >>> 6}). */
  readonly mapZ: number;
  /** Local X offset inside the map square ({@code 0..63}). */
  readonly localX: number;
  /** Local Z offset inside the map square ({@code 0..63}). */
  readonly localZ: number;
  /** Packed 16-bit region identifier ({@code (mapX << 8) | mapZ}). */
  readonly regionId: number;
}

/** Constructs an immutable {@link Coord} clamped to valid revision-592 world bounds. */
export function createCoord(x: number, z: number, plane = 0): Coord {
  return {
    x: Math.max(0, Math.min(MAX_WORLD_COORD, Math.trunc(x))),
    z: Math.max(0, Math.min(MAX_WORLD_COORD, Math.trunc(z))),
    plane: Math.max(0, Math.min(MAX_WORLD_PLANE, Math.trunc(plane))),
  };
}

/** Returns true when two coordinates denote the exact same tile and plane. */
export function coordEquals(a: Coord, b: Coord): boolean {
  return a.x === b.x && a.z === b.z && a.plane === b.plane;
}

/** Returns a clamped {@link Coord} translated by {@code (dx, dz, dPlane)}. */
export function coordOffset(base: Coord, dx: number, dz: number, dPlane = 0): Coord {
  return createCoord(base.x + dx, base.z + dz, base.plane + dPlane);
}

/** Packs {@code coord} into the 30-bit revision-592 integer {@code (plane << 28) | (x << 14) | z}. */
export function packCoord(coord: Coord): number {
  return ((coord.plane & 0x3) << 28) | ((coord.x & 0x3fff) << 14) | (coord.z & 0x3fff);
}

/** Unpacks a 30-bit revision-592 packed coordinate integer into a {@link Coord}. */
export function unpackCoord(packed: number): Coord {
  return {
    plane: (packed >>> 28) & 0x3,
    x: (packed >>> 14) & 0x3fff,
    z: packed & 0x3fff,
  };
}

/** Decomposes {@code coord} into 64x64 map-square, local offsets, and region ID. */
export function decomposeCoord(coord: Coord): MapSquareDecomposition {
  const mapX = coord.x >>> 6;
  const mapZ = coord.z >>> 6;
  return {
    plane: coord.plane,
    mapX,
    mapZ,
    localX: coord.x & 63,
    localZ: coord.z & 63,
    regionId: (mapX << 8) | mapZ,
  };
}
