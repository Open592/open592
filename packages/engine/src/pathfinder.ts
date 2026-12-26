import { CLIP_FLAGS } from "./clipFlags.ts";
import type { ClipMap } from "./collisionMap.ts";

const WINDOW = 128;
const CENTRE = WINDOW / 2;
const QUEUE_SIZE = 4096;
const QUEUE_MASK = QUEUE_SIZE - 1;
const UNREACHED = 99_999_999;
const APPROACH_COST_LIMIT = 100;
const APPROACH_RADIUS = 10;

const BLOCK_TILE = CLIP_FLAGS.BLOCKED_TILE | CLIP_FLAGS.FLOOR_DECORATION | CLIP_FLAGS.OCCUPIED;
const BLOCK_WEST = BLOCK_TILE | CLIP_FLAGS.WALL_E;
const BLOCK_EAST = BLOCK_TILE | CLIP_FLAGS.WALL_W;
const BLOCK_SOUTH = BLOCK_TILE | CLIP_FLAGS.WALL_N;
const BLOCK_NORTH = BLOCK_TILE | CLIP_FLAGS.WALL_S;
const BLOCK_SOUTH_WEST = BLOCK_TILE | CLIP_FLAGS.WALL_NE | CLIP_FLAGS.WALL_E | CLIP_FLAGS.WALL_N;
const BLOCK_SOUTH_EAST = BLOCK_TILE | CLIP_FLAGS.WALL_NW | CLIP_FLAGS.WALL_W | CLIP_FLAGS.WALL_N;
const BLOCK_NORTH_WEST = BLOCK_TILE | CLIP_FLAGS.WALL_SE | CLIP_FLAGS.WALL_E | CLIP_FLAGS.WALL_S;
const BLOCK_NORTH_EAST = BLOCK_TILE | CLIP_FLAGS.WALL_SW | CLIP_FLAGS.WALL_W | CLIP_FLAGS.WALL_S;

/** Absolute world tile coordinates on the active plane. */
export interface TilePoint {
  /** Absolute X coordinate. */
  readonly x: number;
  /** Absolute Z coordinate. */
  readonly z: number;
}

/** Corner-waypoint route produced by {@link findPath}. */
export interface PathResult {
  /** Corner waypoints excluding the start tile; empty when no movement is possible. */
  readonly waypoints: readonly TilePoint[];
  /** True when the exact target tile was reached rather than an adjacent approach fallback. */
  readonly exact: boolean;
}

class RouteSearch {
  readonly #clip: ClipMap;
  readonly #plane: number;
  readonly #originX: number;
  readonly #originZ: number;
  readonly #directions = new Uint8Array(WINDOW * WINDOW);
  readonly #costs = new Int32Array(WINDOW * WINDOW);
  readonly #queueX = new Int32Array(QUEUE_SIZE);
  readonly #queueZ = new Int32Array(QUEUE_SIZE);
  #head = 0;
  #tail = 0;

  constructor(clip: ClipMap, plane: number, startX: number, startZ: number) {
    this.#clip = clip;
    this.#plane = plane;
    this.#originX = startX - CENTRE;
    this.#originZ = startZ - CENTRE;
    this.#costs.fill(UNREACHED);
  }

  #flag(x: number, z: number): number {
    const localX = x - this.#clip.baseX;
    const localZ = z - this.#clip.baseZ;
    if (
      localX <= 0 ||
      localZ <= 0 ||
      localX >= this.#clip.size - 1 ||
      localZ >= this.#clip.size - 1
    ) {
      return CLIP_FLAGS.FRINGE;
    }
    return this.#clip.flags(this.#plane, x, z);
  }

  #enqueue(x: number, z: number, dir: number, cost: number): void {
    const idx = (x - this.#originX) * WINDOW + (z - this.#originZ);
    this.#directions[idx] = dir;
    this.#costs[idx] = cost;
    this.#queueX[this.#tail] = x;
    this.#queueZ[this.#tail] = z;
    this.#tail = (this.#tail + 1) & QUEUE_MASK;
  }

  #canVisit(wx: number, wz: number, x: number, z: number, mask: number): boolean {
    return (this.#directions[wx * WINDOW + wz] ?? 0) === 0 && (this.#flag(x, z) & mask) === 0;
  }

  fill(startX: number, startZ: number, destX: number, destZ: number): boolean {
    this.#enqueue(startX, startZ, 99, 0);

    while (this.#head !== this.#tail) {
      const x = this.#queueX[this.#head] ?? 0;
      const z = this.#queueZ[this.#head] ?? 0;
      this.#head = (this.#head + 1) & QUEUE_MASK;
      if (x === destX && z === destZ) {
        return true;
      }

      const wx = x - this.#originX;
      const wz = z - this.#originZ;
      const nextCost = (this.#costs[wx * WINDOW + wz] ?? 0) + 1;

      if (wx > 0 && this.#canVisit(wx - 1, wz, x - 1, z, BLOCK_WEST)) {
        this.#enqueue(x - 1, z, 2, nextCost);
      }
      if (wx < WINDOW - 1 && this.#canVisit(wx + 1, wz, x + 1, z, BLOCK_EAST)) {
        this.#enqueue(x + 1, z, 8, nextCost);
      }
      if (wz > 0 && this.#canVisit(wx, wz - 1, x, z - 1, BLOCK_SOUTH)) {
        this.#enqueue(x, z - 1, 1, nextCost);
      }
      if (wz < WINDOW - 1 && this.#canVisit(wx, wz + 1, x, z + 1, BLOCK_NORTH)) {
        this.#enqueue(x, z + 1, 4, nextCost);
      }
      this.#expandDiagonals(x, z, wx, wz, nextCost);
    }
    return false;
  }

  #expandDiagonals(x: number, z: number, wx: number, wz: number, cost: number): void {
    if (
      wx > 0 &&
      wz > 0 &&
      this.#canVisit(wx - 1, wz - 1, x - 1, z - 1, BLOCK_SOUTH_WEST) &&
      (this.#flag(x - 1, z) & BLOCK_WEST) === 0 &&
      (this.#flag(x, z - 1) & BLOCK_SOUTH) === 0
    ) {
      this.#enqueue(x - 1, z - 1, 3, cost);
    }
    if (
      wx < WINDOW - 1 &&
      wz > 0 &&
      this.#canVisit(wx + 1, wz - 1, x + 1, z - 1, BLOCK_SOUTH_EAST) &&
      (this.#flag(x + 1, z) & BLOCK_EAST) === 0 &&
      (this.#flag(x, z - 1) & BLOCK_SOUTH) === 0
    ) {
      this.#enqueue(x + 1, z - 1, 9, cost);
    }
    if (
      wx > 0 &&
      wz < WINDOW - 1 &&
      this.#canVisit(wx - 1, wz + 1, x - 1, z + 1, BLOCK_NORTH_WEST) &&
      (this.#flag(x - 1, z) & BLOCK_WEST) === 0 &&
      (this.#flag(x, z + 1) & BLOCK_NORTH) === 0
    ) {
      this.#enqueue(x - 1, z + 1, 6, cost);
    }
    if (
      wx < WINDOW - 1 &&
      wz < WINDOW - 1 &&
      this.#canVisit(wx + 1, wz + 1, x + 1, z + 1, BLOCK_NORTH_EAST) &&
      (this.#flag(x + 1, z) & BLOCK_EAST) === 0 &&
      (this.#flag(x, z + 1) & BLOCK_NORTH) === 0
    ) {
      this.#enqueue(x + 1, z + 1, 12, cost);
    }
  }

  nearestReached(destX: number, destZ: number): TilePoint | undefined {
    let bestDist = Number.POSITIVE_INFINITY;
    let bestCost = Number.POSITIVE_INFINITY;
    let best: TilePoint | undefined;

    for (let x = destX - APPROACH_RADIUS; x <= destX + APPROACH_RADIUS; x += 1) {
      const wx = x - this.#originX;
      if (wx < 0 || wx >= WINDOW) {
        continue;
      }
      for (let z = destZ - APPROACH_RADIUS; z <= destZ + APPROACH_RADIUS; z += 1) {
        const wz = z - this.#originZ;
        if (wz < 0 || wz >= WINDOW) {
          continue;
        }
        const cost = this.#costs[wx * WINDOW + wz] ?? UNREACHED;
        if (cost >= APPROACH_COST_LIMIT) {
          continue;
        }
        const dx = x - destX;
        const dz = z - destZ;
        const distSq = dx * dx + dz * dz;
        if (distSq < bestDist || (distSq === bestDist && cost < bestCost)) {
          bestDist = distSq;
          bestCost = cost;
          best = { x, z };
        }
      }
    }
    return best;
  }

  extractWaypoints(startX: number, startZ: number, endX: number, endZ: number): TilePoint[] {
    const points: TilePoint[] = [{ x: endX, z: endZ }];
    let x = endX;
    let z = endZ;
    let dir = this.#directions[(x - this.#originX) * WINDOW + (z - this.#originZ)] ?? 0;
    let prevDir = dir;
    let guard = WINDOW * WINDOW;

    while (x !== startX || z !== startZ) {
      guard -= 1;
      if (guard <= 0) {
        return [];
      }
      if (dir !== prevDir) {
        prevDir = dir;
        points.push({ x, z });
      }
      if ((dir & 0x1) !== 0) {
        z += 1;
      } else if ((dir & 0x4) !== 0) {
        z -= 1;
      }
      if ((dir & 0x2) !== 0) {
        x += 1;
      } else if ((dir & 0x8) !== 0) {
        x -= 1;
      }
      dir = this.#directions[(x - this.#originX) * WINDOW + (z - this.#originZ)] ?? 0;
    }

    points.reverse();
    return points;
  }
}

/** Runs the 128x128 BFS route finder over Tier 1 physical collision flags on {@code clip}. */
export function findPath(
  clip: ClipMap,
  plane: number,
  startX: number,
  startZ: number,
  destX: number,
  destZ: number,
  approach = true,
): PathResult {
  if (plane < 0 || plane >= 4) {
    return { waypoints: [], exact: false };
  }
  if (Math.abs(destX - startX) >= CENTRE || Math.abs(destZ - startZ) >= CENTRE) {
    return { waypoints: [], exact: false };
  }

  const search = new RouteSearch(clip, plane, startX, startZ);
  const exact = search.fill(startX, startZ, destX, destZ);
  let target: TilePoint | undefined = exact ? { x: destX, z: destZ } : undefined;
  if (target === undefined && approach) {
    target = search.nearestReached(destX, destZ);
  }
  if (target === undefined || (target.x === startX && target.z === startZ)) {
    return { waypoints: [], exact };
  }
  return {
    waypoints: search.extractWaypoints(startX, startZ, target.x, target.z),
    exact,
  };
}

/** Validates a single 1-tile step {@code (dx, dz)} against live collision flags on {@code clip}. */
export function canStep(
  clip: ClipMap,
  plane: number,
  x: number,
  z: number,
  dx: number,
  dz: number,
): boolean {
  if (dx === 0 && dz === 0) {
    return true;
  }
  if (dx === 0) {
    const mask = dz > 0 ? BLOCK_NORTH : BLOCK_SOUTH;
    return (clip.flags(plane, x, z + dz) & mask) === 0;
  }
  if (dz === 0) {
    const mask = dx > 0 ? BLOCK_EAST : BLOCK_WEST;
    return (clip.flags(plane, x + dx, z) & mask) === 0;
  }
  const sideX = dx > 0 ? BLOCK_EAST : BLOCK_WEST;
  const sideZ = dz > 0 ? BLOCK_NORTH : BLOCK_SOUTH;
  let corner: number;
  if (dx > 0) {
    corner = dz > 0 ? BLOCK_NORTH_EAST : BLOCK_SOUTH_EAST;
  } else {
    corner = dz > 0 ? BLOCK_NORTH_WEST : BLOCK_SOUTH_WEST;
  }
  return (
    (clip.flags(plane, x + dx, z + dz) & corner) === 0 &&
    (clip.flags(plane, x + dx, z) & sideX) === 0 &&
    (clip.flags(plane, x, z + dz) & sideZ) === 0
  );
}
