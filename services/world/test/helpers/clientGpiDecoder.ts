import { expect } from "vitest";

import { BitReader, GPI_MASKS, PacketBuffer } from "@open592/protocol";

import { MAX_PLAYERS } from "../../src/world/gpi.ts";
import { MOVE_TYPE } from "../../src/world/playerAppearance.ts";

/** Simulated revision-592 client GPI coordinate and scene state. */
export interface ClientSimState {
  /** Current absolute X coordinate tracked by the simulated client. */
  x: number;
  /** Current absolute Z coordinate tracked by the simulated client. */
  z: number;
  /** Current plane index (0..3). */
  plane: number;
  /** Active scene base X origin. */
  baseX: number;
  /** Active scene base Z origin. */
  baseZ: number;
  /** Current GPI skip-flag byte for the local player slot. */
  skipFlag: number;
}

/** Decoded GPI spot-animation extended mask payload. */
export interface SpotAnimDecoded {
  /** Archive 21 SpotAnimType id, or -1 if cleared. */
  readonly id: number;
  /** Height offset in client units. */
  readonly height: number;
  /** Delay in 20ms client cycles. */
  readonly delay: number;
  /** Rotation/flags byte. */
  readonly rotation: number;
}

/** Decoded result of one revision-592 {@code PLAYER_INFO} tick mirroring {@code PlayerInfo.java}. */
export interface DecodedGpiTick {
  /** Resulting absolute X coordinate after the tick. */
  readonly x: number;
  /** Resulting absolute Z coordinate after the tick. */
  readonly z: number;
  /** Resulting plane index after the tick. */
  readonly plane: number;
  /** True when the client snaps via {@code PlayerEntity.teleport} ({@code TEMP_MOVE_TYPE = 127}). */
  readonly movedViaTeleport: boolean;
  /** Decoded multi-byte extended mask bitfield. */
  readonly mask: number;
  /** Optional decoded mask 0x40 facing yaw. */
  readonly faceDirection?: number;
  /** Optional decoded mask 0x400 forced chat text. */
  readonly say?: string;
  /** Optional decoded mask 0x8 animation payload. */
  readonly anim?: { readonly id: number; readonly delay: number };
  /** Optional decoded mask 0x1000 primary spot-animation payload. */
  readonly spotAnim1?: SpotAnimDecoded;
  /** Optional decoded mask 0x40000 secondary spot-animation payload. */
  readonly spotAnim2?: SpotAnimDecoded;
  /** Optional decoded mask 0x1 persistent movement speed. */
  readonly moveType?: number;
  /** Optional decoded mask 0x200 temporary movement speed. */
  readonly tempMoveType?: number;
  /** Optional decoded mask 0x20 appearance blob byte length. */
  readonly appearanceLength?: number;
}

function readSkipCount(reader: BitReader): number {
  const mode = reader.readBits(2);
  if (mode === 0) {
    return 0;
  }
  if (mode === 1) {
    return reader.readBits(5);
  }
  if (mode === 2) {
    return reader.readBits(8);
  }
  return reader.readBits(11);
}

function toSigned5(v: number): number {
  return v > 15 ? v - 32 : v;
}

function toSigned8(v: number): number {
  return v > 127 ? v - 256 : v;
}

function decodeG4Alt3(buf: PacketBuffer): number {
  const b2 = buf.g1();
  const b3 = buf.g1();
  const b0 = buf.g1();
  const b1 = buf.g1();
  return ((b3 << 24) | (b2 << 16) | (b1 << 8) | b0) >>> 0;
}

function decodeMoveUpdate(
  reader: BitReader,
  state: ClientSimState,
  routeX: number,
  routeZ: number,
): { readonly nextRouteX: number; readonly nextRouteZ: number; readonly plane: number } {
  const moveMode = reader.readBits(2);
  if (moveMode === 1) {
    const dir = reader.readBits(3);
    const dxs = [-1, 0, 1, -1, 1, -1, 0, 1];
    const dzs = [-1, -1, -1, 0, 0, 1, 1, 1];
    return {
      nextRouteX: routeX + (dxs[dir] ?? 0),
      nextRouteZ: routeZ + (dzs[dir] ?? 0),
      plane: state.plane,
    };
  }
  if (moveMode !== 3) {
    return { nextRouteX: routeX, nextRouteZ: routeZ, plane: state.plane };
  }
  if (reader.readBits(1) === 0) {
    const packed = reader.readBits(12);
    return {
      nextRouteX: routeX + toSigned5((packed & 0x3e0) >>> 5),
      nextRouteZ: routeZ + toSigned5(packed & 0x1f),
      plane: (state.plane + (packed >>> 10)) & 3,
    };
  }
  const packed = reader.readBits(30);
  const dx = (packed >>> 14) & 0x3fff;
  const dz = packed & 0x3fff;
  return {
    nextRouteX: ((state.baseX + routeX + dx) & 0x3fff) - state.baseX,
    nextRouteZ: ((state.baseZ + routeZ + dz) & 0x3fff) - state.baseZ,
    plane: (state.plane + (packed >>> 28)) & 3,
  };
}

function hasMask(mask: number, bit: number): boolean {
  return (mask & bit) === bit;
}

function decodeExtendedMasks(
  tail: PacketBuffer,
): Omit<DecodedGpiTick, "x" | "z" | "plane" | "movedViaTeleport"> {
  let mask = tail.g1();
  if (hasMask(mask, GPI_MASKS.CONTINUATION_BYTE2)) {
    mask += tail.g1() << 8;
  }
  if (hasMask(mask, GPI_MASKS.CONTINUATION_BYTE3)) {
    mask += tail.g1() << 16;
  }
  const faceDirection = hasMask(mask, GPI_MASKS.FACE_DIRECTION) ? tail.g2() : undefined;
  const say = hasMask(mask, GPI_MASKS.SAY) ? tail.gjstr() : undefined;
  let spotAnim2: SpotAnimDecoded | undefined;
  if (hasMask(mask, GPI_MASKS.SPOTANIM_2)) {
    const rawId = tail.g2Alt1();
    const packed = decodeG4Alt3(tail);
    spotAnim2 = {
      id: rawId === 0xffff ? -1 : rawId,
      height: packed >>> 16,
      delay: packed & 0xffff,
      rotation: tail.g1Alt2(),
    };
  }
  const moveType = hasMask(mask, GPI_MASKS.MOVE_TYPE) ? toSigned8(tail.g1Alt2()) : undefined;
  let spotAnim1: SpotAnimDecoded | undefined;
  if (hasMask(mask, GPI_MASKS.SPOTANIM_1)) {
    const rawId = tail.g2Alt1();
    const packed = tail.g4();
    spotAnim1 = {
      id: rawId === 0xffff ? -1 : rawId,
      height: packed >>> 16,
      delay: packed & 0xffff,
      rotation: tail.g1Alt3(),
    };
  }
  let anim: { readonly id: number; readonly delay: number } | undefined;
  if (hasMask(mask, GPI_MASKS.ANIM)) {
    const rawId = tail.g2();
    anim = { id: rawId === 0xffff ? -1 : rawId, delay: tail.g1() };
  }
  const tempMoveType = hasMask(mask, GPI_MASKS.TEMP_MOVE_TYPE)
    ? toSigned8(tail.g1Alt2())
    : undefined;
  let appearanceLength: number | undefined;
  if (hasMask(mask, GPI_MASKS.APPEARANCE)) {
    appearanceLength = tail.g1();
    tail.skip(appearanceLength);
  }
  return {
    mask,
    ...(faceDirection === undefined ? {} : { faceDirection }),
    ...(say === undefined ? {} : { say }),
    ...(anim === undefined ? {} : { anim }),
    ...(spotAnim1 === undefined ? {} : { spotAnim1 }),
    ...(spotAnim2 === undefined ? {} : { spotAnim2 }),
    ...(moveType === undefined ? {} : { moveType }),
    ...(tempMoveType === undefined ? {} : { tempMoveType }),
    ...(appearanceLength === undefined ? {} : { appearanceLength }),
  };
}

/** Decodes a single-player {@code PLAYER_INFO} payload using the exact revision-592 client logic. */
export function decodeClientGpiTick(raw: Uint8Array, state: ClientSimState): DecodedGpiTick {
  const reader = new BitReader(raw);
  const passActive = (state.skipFlag & 1) === 0 ? 0 : 1;
  let routeX = state.x - state.baseX;
  let routeZ = state.z - state.baseZ;
  let plane = state.plane;
  let pendingMask = false;

  for (let pass = 0; pass < 2; pass += 1) {
    if (pass === passActive && reader.readBits(1) === 1) {
      pendingMask = reader.readBits(1) === 1;
      const moved = decodeMoveUpdate(reader, state, routeX, routeZ);
      routeX = moved.nextRouteX;
      routeZ = moved.nextRouteZ;
      plane = moved.plane;
    } else if (pass === passActive) {
      readSkipCount(reader);
    }
    reader.byteAlign();
  }

  let tailOffset = 0;
  for (let outsidePass = 0; outsidePass < 2; outsidePass += 1) {
    if (outsidePass === 1) {
      expect(reader.readBits(1)).toBe(0);
      expect(readSkipCount(reader)).toBe(MAX_PLAYERS - 3);
    }
    tailOffset = reader.byteAlign();
  }

  const tail = new PacketBuffer(raw.slice(tailOffset));
  const masks = pendingMask ? decodeExtendedMasks(tail) : { mask: 0 };
  expect(tail.remaining).toBe(0);

  state.x = state.baseX + routeX;
  state.z = state.baseZ + routeZ;
  state.plane = plane;

  return {
    ...masks,
    x: state.x,
    z: state.z,
    plane: state.plane,
    movedViaTeleport: pendingMask && masks.tempMoveType === MOVE_TYPE.TELEPORT,
  };
}
