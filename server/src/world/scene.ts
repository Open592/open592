import { mapSquareKey } from "../cache/mapData.ts";
import type { ServerPacket } from "../engine/packetFraming.ts";
import { ZERO_XTEA_KEY } from "../engine/xtea.ts";
import type { XteaKey } from "../engine/xtea.ts";
import type { ClipSource } from "./clipSource.ts";
import type { ClipMap } from "./collisionMap.ts";
import { buildRebuildNormal, DEFAULT_BUILD_SIZE, DEFAULT_BUILD_SIZE_INDEX } from "./packets.ts";

const REBUILD_MARGIN_ZONES = 4;

/** Map square coordinate pair {@code (mapX, mapZ)} representing a 64x64 region. */
export interface MapSquareCoord {
  /** Region X coordinate ({@code worldX >> 6}). */
  readonly mapX: number;
  /** Region Z coordinate ({@code worldZ >> 6}). */
  readonly mapZ: number;
}

/** Tracks the client's active 104-tile scene window, XTEA map keys, and collision grid. */
export class Scene {
  readonly #keys: ReadonlyMap<number, XteaKey>;
  readonly #clipSource: ClipSource | undefined;
  readonly #buildSize: number;
  readonly #sizeIndex: number;
  #centreZoneX: number | undefined;
  #centreZoneZ: number | undefined;
  #plane = 0;
  #clip: ClipMap | undefined;

  /** Creates a scene window controller backed by {@code keys} and an optional {@code clipSource}. */
  constructor(
    keys: ReadonlyMap<number, XteaKey>,
    clipSource?: ClipSource,
    buildSize: number = DEFAULT_BUILD_SIZE,
    sizeIndex: number = DEFAULT_BUILD_SIZE_INDEX,
  ) {
    this.#keys = keys;
    this.#clipSource = clipSource;
    this.#buildSize = buildSize;
    this.#sizeIndex = sizeIndex;
  }

  /** Width and height of the build area in tiles. */
  get buildSize(): number {
    return this.#buildSize;
  }

  /** Half-width of the build area in 8-tile zones ({@code buildSize >> 4}). */
  get halfZones(): number {
    return this.#buildSize >>> 4;
  }

  /** Absolute X origin of the current scene window. */
  get baseX(): number {
    return ((this.#centreZoneX ?? 0) - this.halfZones) * 8;
  }

  /** Absolute Z origin of the current scene window. */
  get baseZ(): number {
    return ((this.#centreZoneZ ?? 0) - this.halfZones) * 8;
  }

  /** Active scene collision map, or {@code undefined} when collision is disabled. */
  get clip(): ClipMap | undefined {
    return this.#clip;
  }

  /** Active scene centre zone X, or {@code undefined} prior to the first rebuild. */
  get centreZoneX(): number | undefined {
    return this.#centreZoneX;
  }

  /** Active scene centre zone Z, or {@code undefined} prior to the first rebuild. */
  get centreZoneZ(): number | undefined {
    return this.#centreZoneZ;
  }

  /** Returns map squares covered by {@code (zoneX, zoneZ)} in exact client mapX-outer, mapZ-inner order. */
  windowSquares(zoneX: number, zoneZ: number): MapSquareCoord[] {
    const half = this.halfZones;
    const minMapX = Math.floor((zoneX - half) / 8);
    const maxMapX = Math.floor((zoneX + half) / 8);
    const minMapZ = Math.floor((zoneZ - half) / 8);
    const maxMapZ = Math.floor((zoneZ + half) / 8);
    const squares: MapSquareCoord[] = [];
    for (let mapX = minMapX; mapX <= maxMapX; mapX += 1) {
      for (let mapZ = minMapZ; mapZ <= maxMapZ; mapZ += 1) {
        squares.push({ mapX, mapZ });
      }
    }
    return squares;
  }

  /** Returns the ordered XTEA keys matching {@link windowSquares} (zero keys for plaintext squares). */
  keysFor(zoneX: number, zoneZ: number): XteaKey[] {
    return this.windowSquares(zoneX, zoneZ).map(
      (sq) => this.#keys.get(mapSquareKey(sq.mapX, sq.mapZ)) ?? ZERO_XTEA_KEY,
    );
  }

  /** Returns true when {@code (x, z, plane)} has moved within {@code 4} zones of the window edge. */
  needsRebuild(x: number, z: number, plane: number): boolean {
    if (this.#centreZoneX === undefined || this.#centreZoneZ === undefined) {
      return true;
    }
    if (plane !== this.#plane) {
      return true;
    }
    const limit = this.halfZones - REBUILD_MARGIN_ZONES;
    return (
      Math.abs((x >>> 3) - this.#centreZoneX) > limit ||
      Math.abs((z >>> 3) - this.#centreZoneZ) > limit
    );
  }

  /** Recentres the scene on {@code (x, z, plane)}, rebuilds collision, and returns {@code REBUILD_NORMAL}. */
  rebuild(x: number, z: number, plane: number, force = true): ServerPacket {
    this.#centreZoneX = x >>> 3;
    this.#centreZoneZ = z >>> 3;
    this.#plane = plane;
    const keys = this.keysFor(this.#centreZoneX, this.#centreZoneZ);
    if (this.#clipSource !== undefined) {
      this.#clip = this.#clipSource.build(this.baseX, this.baseZ, this.#buildSize);
    }
    return buildRebuildNormal(this.#centreZoneX, this.#centreZoneZ, keys, force, this.#sizeIndex);
  }
}
