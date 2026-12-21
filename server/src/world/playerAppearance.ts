import { GPI_MASKS } from "../engine/opcodes.ts";
import { PacketBuffer } from "../engine/packetBuffer.ts";

/** GPI movement speed types written under extended mask {@code 0x1}. */
export const MOVE_TYPE = {
  CRAWL: 0,
  WALK: 1,
  RUN: 2,
} as const;

const KIT_BASE = 256;
const SLOT_COUNT = 12;
const COLOUR_COUNT = 5;

const WALK_DIRECTIONS: ReadonlyMap<string, number> = new Map<string, number>([
  ["-1,-1", 0],
  ["0,-1", 1],
  ["1,-1", 2],
  ["-1,0", 3],
  ["1,0", 4],
  ["-1,1", 5],
  ["0,1", 6],
  ["1,1", 7],
]);

const RUN_DIRECTIONS: ReadonlyMap<string, number> = new Map<string, number>([
  ["-2,-2", 0],
  ["-1,-2", 1],
  ["0,-2", 2],
  ["1,-2", 3],
  ["2,-2", 4],
  ["-2,-1", 5],
  ["2,-1", 6],
  ["-2,0", 7],
  ["2,0", 8],
  ["-2,1", 9],
  ["2,1", 10],
  ["-2,2", 11],
  ["-1,2", 12],
  ["0,2", 13],
  ["1,2", 14],
  ["2,2", 15],
]);

/** Looks up the 3-bit GPI walk direction code for a single-tile delta {@code (dx, dz)}. */
export function walkDirectionCode(dx: number, dz: number): number | undefined {
  return WALK_DIRECTIONS.get(`${dx},${dz}`);
}

/** Looks up the 4-bit GPI run direction code for a two-step delta {@code (dx, dz)}. */
export function runDirectionCode(dx: number, dz: number): number | undefined {
  return RUN_DIRECTIONS.get(`${dx},${dz}`);
}

/** Player appearance data serialized into GPI extended mask {@code 0x20}. */
export interface PlayerAppearance {
  /** Login or display name rendered above/on right-click. */
  readonly name: string;
  /** Female gender flag (false = male, true = female). */
  readonly female: boolean;
  /** Combat level shown in right-click options. */
  readonly combatLevel: number;
  /** Render/animation set id (BAS); 1426 is the standard unarmed biped set. */
  readonly bas: number;
  /** Identity kit ids indexed by body slot (0..11). */
  readonly body: ReadonlyMap<number, number>;
  /** Five recolour palette indices (hair, torso, legs, feet, skin). */
  readonly colours: readonly [number, number, number, number, number];
}

/** Creates the classic default male Lumbridge appearance for {@code name}. */
export function createDefaultMaleAppearance(name: string, combatLevel = 3): PlayerAppearance {
  return {
    name,
    female: false,
    combatLevel,
    bas: 1426,
    body: new Map<number, number>([
      [4, 18],
      [6, 26],
      [7, 36],
      [8, 0],
      [9, 33],
      [10, 42],
      [11, 10],
    ]),
    colours: [0, 0, 0, 0, 0],
  };
}

/** Encodes a {@link PlayerAppearance} blob for {@code Class16_Sub1_Sub5_Sub1.method3422}. */
export function encodeAppearanceBlob(appearance: PlayerAppearance): Uint8Array {
  const buf = new PacketBuffer(64);
  buf.p1(appearance.female ? 1 : 0);
  buf.p1(0);
  buf.p1(0xff);
  buf.p1(0xff);

  for (let slot = 0; slot < SLOT_COUNT; slot += 1) {
    const kit = appearance.body.get(slot);
    if (kit === undefined) {
      buf.p1(0);
    } else {
      buf.p2(KIT_BASE + kit);
    }
  }
  for (let i = 0; i < COLOUR_COUNT; i += 1) {
    buf.p1(appearance.colours[i] ?? 0);
  }
  buf.p2(appearance.bas);
  buf.pjstr(appearance.name);
  buf.p1(appearance.combatLevel & 0xff);
  buf.p1(appearance.combatLevel & 0xff);
  buf.p1(0xff);
  buf.p1(0);
  return buf.toUint8Array();
}

/** Mutable per-player world position and pending single-tick GPI state. */
export class PlayerEntity {
  /** Player slot index in {@code 1..2047}. */
  readonly index: number;
  /** Absolute X coordinate. */
  x: number;
  /** Absolute Z coordinate. */
  z: number;
  /** Plane index (0..3). */
  plane: number;
  /** Current visual appearance data. */
  appearance: PlayerAppearance;
  /** Pending movement delta taken during the current tick. */
  step: readonly [number, number] | undefined;
  /** Whether the pending {@link step} should encode as a 4-bit run direction. */
  running = false;
  /** Whether position jumped and must encode as GPI type 3 teleport. */
  teleported = false;
  /** Whether to emit the {@code 0x20} appearance block on the next GPI tick. */
  pendingAppearance = true;
  /** Optional overhead chat line for mask {@code 0x400}. */
  pendingSay: string | undefined;
  /** Optional animation sequence id for mask {@code 0x40}. */
  pendingAnim: number | undefined;
  /** Movement interpolation speed for mask {@code 0x1}. */
  pendingMoveType: number | undefined;

  /** Initializes a player entity at absolute coordinates {@code (x, z, plane)}. */
  constructor(index: number, x: number, z: number, plane: number, appearance: PlayerAppearance) {
    this.index = index;
    this.x = x;
    this.z = z;
    this.plane = plane;
    this.appearance = appearance;
  }

  /** Computes the active GPI extended-update bitmask for the current tick. */
  extendedMask(): number {
    let mask = 0;
    if (this.pendingAnim !== undefined) {
      mask |= GPI_MASKS.ANIM;
    }
    if (this.pendingSay !== undefined) {
      mask |= GPI_MASKS.SAY;
    }
    if (this.pendingMoveType !== undefined) {
      mask |= GPI_MASKS.MOVE_TYPE;
    }
    if (this.pendingAppearance) {
      mask |= GPI_MASKS.APPEARANCE;
    }
    return mask;
  }

  /** Returns true when no movement or extended update occurred (must use skip-run to avoid {@code s:lr}). */
  isIdle(): boolean {
    return this.step === undefined && !this.teleported && this.extendedMask() === 0;
  }

  /** Clears all single-tick movement and extended-update flags after GPI encoding. */
  clearTick(): void {
    this.step = undefined;
    this.running = false;
    this.teleported = false;
    this.pendingAppearance = false;
    this.pendingSay = undefined;
    this.pendingAnim = undefined;
    this.pendingMoveType = undefined;
  }
}
