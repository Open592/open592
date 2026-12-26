import { BitWriter, GPI_MASKS, GPI_MASK_ORDER, PacketBuffer, concatBytes } from "@open592/protocol";

import {
  MOVE_TYPE,
  encodeAppearanceBlob,
  runDirectionCode,
  walkDirectionCode,
} from "./playerAppearance.ts";
import type { PlayerEntity } from "./playerAppearance.ts";

/** Total player slots in the revision-592 GPI array (indices 1..2047 are valid players). */
export const MAX_PLAYERS = 2048;

/** Exact byte size of the revision-592 GPI login initialization bit block. */
export const GPI_LOGIN_BLOCK_BYTES = 4608;

function writeSkipRun(writer: BitWriter, count: number): void {
  writer.writeBits(0, 1);
  const remaining = count - 1;
  if (remaining === 0) {
    writer.writeBits(0, 2);
  } else if (remaining < 32) {
    writer.writeBits(1, 2);
    writer.writeBits(remaining, 5);
  } else if (remaining < 256) {
    writer.writeBits(2, 2);
    writer.writeBits(remaining, 8);
  } else {
    writer.writeBits(3, 2);
    writer.writeBits(remaining, 11);
  }
}

/** Stateful revision-592 GPI encoder maintaining the client's 4-block skip flags. */
export class PlayerInfoEncoder {
  readonly #localIndex: number;
  readonly #players = new Map<number, PlayerEntity>();
  readonly #flags = new Uint8Array(MAX_PLAYERS);
  #baseX = 0;
  #baseZ = 0;

  /** Creates a GPI encoder anchored to {@code localIndex} in {@code 1..2047}. */
  constructor(localIndex: number) {
    this.#localIndex = localIndex;
  }

  /** Local player slot index. */
  get localIndex(): number {
    return this.#localIndex;
  }

  /** Registers a player entity into the encoder's known set. */
  addPlayer(entity: PlayerEntity): void {
    this.#players.set(entity.index, entity);
  }

  /** Last synchronized scene base X origin. */
  get baseX(): number {
    return this.#baseX;
  }

  /** Last synchronized scene base Z origin. */
  get baseZ(): number {
    return this.#baseZ;
  }

  /** Updates the scene base origin tracked alongside the client's active scene window. */
  rebase(baseX: number, baseZ: number): void {
    this.#baseX = baseX;
    this.#baseZ = baseZ;
  }

  /** Builds the exact 4608-byte GPI-init bit block embedded in the login world packet. */
  buildLoginBlock(): Uint8Array {
    const local = this.#players.get(this.#localIndex);
    if (local === undefined) {
      throw new Error(`Missing local player entity for slot ${this.#localIndex}`);
    }
    const writer = new BitWriter(GPI_LOGIN_BLOCK_BYTES);
    const packedPos = ((local.plane & 0x3) << 28) | ((local.x & 0x3fff) << 14) | (local.z & 0x3fff);
    writer.writeBits(packedPos, 30);
    for (let index = 1; index < MAX_PLAYERS; index += 1) {
      if (index !== this.#localIndex) {
        writer.writeBits(0, 18);
      }
    }
    this.#flags.fill(0);
    local.markSynced();
    const block = writer.toUint8Array();
    if (block.length !== GPI_LOGIN_BLOCK_BYTES) {
      throw new Error(
        `GPI login block is ${block.length} bytes, expected ${GPI_LOGIN_BLOCK_BYTES}`,
      );
    }
    return block;
  }

  /** Builds one tick's opcode-97 {@code PLAYER_INFO} payload and advances client skip flags. */
  buildTick(): Uint8Array {
    const known: number[] = [];
    const unknown: number[] = [];
    for (let i = 1; i < MAX_PLAYERS; i += 1) {
      if (this.#players.has(i)) {
        known.push(i);
      } else {
        unknown.push(i);
      }
    }

    const extended: PlayerEntity[] = [];
    const parts: Uint8Array[] = [
      this.#encodeKnownBlock(known, false, extended),
      this.#encodeKnownBlock(known, true, extended),
      this.#encodeUnknownSkipBlock(unknown, true),
      this.#encodeUnknownSkipBlock(unknown, false),
    ];

    for (const entity of extended) {
      parts.push(this.#encodeExtendedSection(entity));
    }
    for (let i = 1; i < MAX_PLAYERS; i += 1) {
      this.#flags[i] = (this.#flags[i] ?? 0) >>> 1;
    }
    for (const entity of this.#players.values()) {
      entity.markSynced();
      entity.clearTick();
    }
    return concatBytes(parts);
  }

  #selects(index: number, wantSet: boolean): boolean {
    return ((this.#flags[index] ?? 0) & 0x1) === (wantSet ? 1 : 0);
  }

  #encodeKnownBlock(
    indices: readonly number[],
    wantSet: boolean,
    extended: PlayerEntity[],
  ): Uint8Array {
    const writer = new BitWriter(32);
    let skipped = 0;

    for (const index of indices) {
      if (!this.#selects(index, wantSet)) {
        continue;
      }
      const entity = this.#players.get(index);
      if (entity === undefined || entity.isIdle()) {
        skipped += 1;
        this.#flags[index] = (this.#flags[index] ?? 0) | 0x2;
        continue;
      }
      if (skipped > 0) {
        writeSkipRun(writer, skipped);
        skipped = 0;
      }
      this.#writeUpdate(writer, entity, extended);
    }

    if (skipped > 0) {
      writeSkipRun(writer, skipped);
    }
    return writer.toUint8Array();
  }

  #encodeUnknownSkipBlock(indices: readonly number[], wantSet: boolean): Uint8Array {
    const selected: number[] = [];
    for (const index of indices) {
      if (this.#selects(index, wantSet)) {
        selected.push(index);
      }
    }
    const writer = new BitWriter(8);
    if (selected.length > 0) {
      writeSkipRun(writer, selected.length);
      for (const index of selected) {
        this.#flags[index] = (this.#flags[index] ?? 0) | 0x2;
      }
    }
    return writer.toUint8Array();
  }

  #writeUpdate(writer: BitWriter, entity: PlayerEntity, extended: PlayerEntity[]): void {
    const mask = entity.extendedMask();
    writer.writeBits(1, 1);
    writer.writeBits(mask === 0 ? 0 : 1, 1);
    if (mask !== 0) {
      extended.push(entity);
    }

    if (entity.teleported) {
      const signedDx = entity.x - entity.lastSyncedX;
      const signedDz = entity.z - entity.lastSyncedZ;
      const dPlane = (entity.plane - entity.lastSyncedPlane) & 0x3;
      writer.writeBits(3, 2);
      if (signedDx >= -16 && signedDx <= 15 && signedDz >= -16 && signedDz <= 15) {
        writer.writeBits(0, 1);
        writer.writeBits((dPlane << 10) | ((signedDx & 0x1f) << 5) | (signedDz & 0x1f), 12);
      } else {
        writer.writeBits(1, 1);
        writer.writeBits((dPlane << 28) | ((signedDx & 0x3fff) << 14) | (signedDz & 0x3fff), 30);
      }
      return;
    }

    if (entity.step !== undefined) {
      const [dx, dz] = entity.step;
      const runDir = entity.running ? runDirectionCode(dx, dz) : undefined;
      if (runDir !== undefined) {
        writer.writeBits(2, 2);
        writer.writeBits(runDir, 4);
        return;
      }
      const walkDir = walkDirectionCode(dx, dz);
      if (walkDir !== undefined) {
        writer.writeBits(1, 2);
        writer.writeBits(walkDir, 3);
        return;
      }
    }

    writer.writeBits(0, 2);
  }

  #encodeExtendedSection(entity: PlayerEntity): Uint8Array {
    let mask = entity.extendedMask();
    if (mask > 0xffff) {
      mask |= GPI_MASKS.CONTINUATION_BYTE2 | GPI_MASKS.CONTINUATION_BYTE3;
    } else if (mask > 0xff) {
      mask |= GPI_MASKS.CONTINUATION_BYTE2;
    }

    const buf = new PacketBuffer(64);
    buf.p1(mask & 0xff);
    if ((mask & GPI_MASKS.CONTINUATION_BYTE2) !== 0) {
      buf.p1((mask >>> 8) & 0xff);
    }
    if ((mask & GPI_MASKS.CONTINUATION_BYTE3) !== 0) {
      buf.p1((mask >>> 16) & 0xff);
    }

    for (const bit of GPI_MASK_ORDER) {
      if ((mask & bit) === 0) {
        continue;
      }
      if (bit === GPI_MASKS.FACE_DIRECTION && entity.pendingFaceDirection !== undefined) {
        buf.p2(entity.pendingFaceDirection & 0xffff);
      } else if (bit === GPI_MASKS.SAY && entity.pendingSay !== undefined) {
        buf.pjstr(entity.pendingSay);
      } else if (bit === GPI_MASKS.SPOTANIM_2 && entity.pendingSpotAnim2 !== undefined) {
        const s2 = entity.pendingSpotAnim2;
        buf
          .p2Alt1(s2.id < 0 ? 0xffff : s2.id & 0xffff)
          .p4Alt3(((s2.height & 0xffff) << 16) | (s2.delay & 0xffff))
          .p1Alt2(s2.rotation & 0xff);
      } else if (bit === GPI_MASKS.MOVE_TYPE && entity.pendingMoveType !== undefined) {
        buf.p1Alt2(entity.pendingMoveType);
      } else if (bit === GPI_MASKS.SPOTANIM_1 && entity.pendingSpotAnim1 !== undefined) {
        const s1 = entity.pendingSpotAnim1;
        buf
          .p2Alt1(s1.id < 0 ? 0xffff : s1.id & 0xffff)
          .p4(((s1.height & 0xffff) << 16) | (s1.delay & 0xffff))
          .p1Alt3(s1.rotation & 0xff);
      } else if (bit === GPI_MASKS.ANIM && entity.pendingAnim !== undefined) {
        const anim = entity.pendingAnim;
        buf.p2(anim.id < 0 ? 0xffff : anim.id & 0xffff).p1(anim.delay & 0xff);
      } else if (
        bit === GPI_MASKS.TEMP_MOVE_TYPE &&
        (entity.pendingTempMoveType !== undefined || entity.teleported)
      ) {
        buf.p1Alt2(entity.pendingTempMoveType ?? MOVE_TYPE.TELEPORT);
      } else if (bit === GPI_MASKS.APPEARANCE) {
        const blob = encodeAppearanceBlob(entity.appearance);
        buf.p1(blob.length).pbytes(blob);
      }
    }
    return buf.toUint8Array();
  }
}
