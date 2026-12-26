import { PacketBuffer } from "@open592/protocol";

/** GPI movement speed types written under mask {@code 0x1} (persistent) or {@code 0x200} (temporary). */
export const MOVE_TYPE = {
  CRAWL: 0,
  WALK: 1,
  RUN: 2,
  TELEPORT: 127,
} as const;

/** Pending single-sequence animation payload for GPI extended mask {@code 0x8}. */
export interface PendingAnim {
  /** Archive 20 {@code SeqType} id, or {@code -1} to cancel the active animation. */
  readonly id: number;
  /** Start delay in 20ms client cycles ({@code 0..255}). */
  readonly delay: number;
}

/** Pending graphical effect payload for GPI extended masks {@code 0x1000} (slot 1) and {@code 0x40000} (slot 2). */
export interface PendingSpotAnim {
  /** Archive 21 {@code SpotAnimType} id, or {@code -1} to clear the slot. */
  readonly id: number;
  /** Vertical height offset above ground in client units. */
  readonly height: number;
  /** Start delay in 20ms client cycles ({@code 0..65535}). */
  readonly delay: number;
  /** Packed rotation/flags byte. */
  readonly rotation: number;
}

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
