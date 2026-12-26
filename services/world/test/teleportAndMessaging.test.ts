import { describe, expect, it } from "vitest";

import { MOVE_TYPE, Player, createDefaultMaleAppearance } from "@open592/engine";
import { Logger, MemorySink } from "@open592/logging";
import {
  CONSOLE_COLUMN_SEPARATOR,
  IsaacCipher,
  MESSAGE_KIND,
  PacketBuffer,
  SERVER_OPCODES,
  SERVER_PACKET_SIZES,
  STAFF_RIGHTS,
  createPlayerPrivileges,
} from "@open592/protocol";

import { encodePlayerEffects } from "../src/world/effectEncoder.ts";
import { GameSession } from "../src/world/gameSession.ts";
import { createDefaultProfile } from "../src/world/playerProfile.ts";
import { Scene } from "../src/world/scene.ts";
import { TELEPORT_STYLES } from "../src/world/teleport.ts";
import { decodeClientGpiTick } from "./helpers/clientGpiDecoder.ts";
import type { ClientSimState } from "./helpers/clientGpiDecoder.ts";

interface CapturedPacket {
  readonly opcode: number;
  readonly body: Uint8Array;
}

function createTestLogger(): Logger {
  return new Logger("world-test", "test", "fatal", {}, [new MemorySink()]);
}

function decodeMessagePacket(body: Uint8Array): {
  readonly kind: number;
  readonly sender: string;
  readonly text: string;
} {
  const buf = new PacketBuffer(body);
  const kind = buf.gSmart1Or2();
  buf.g4();
  const flags = buf.g1();
  const sender = (flags & 1) === 1 ? buf.gjstr() : "";
  const text = buf.gjstr();
  return { kind, sender, text };
}

function createSessionHarness(rights: number = STAFF_RIGHTS.JAGEX_MOD): {
  readonly session: GameSession;
  readonly drainPackets: () => CapturedPacket[];
  readonly clientState: ClientSimState;
} {
  const seed = [11, 22, 33, 44] as const;
  const profile = { ...createDefaultProfile("Tester"), rights };
  const decodeCipher = new IsaacCipher(seed.map((w) => (w + 50) >>> 0));
  const freshChunks: Uint8Array[] = [];

  const decodeRaw = (chunks: Uint8Array[]): CapturedPacket[] => {
    const merged = new Uint8Array(chunks.reduce((acc, c) => acc + c.length, 0));
    let off = 0;
    for (const c of chunks) {
      merged.set(c, off);
      off += c.length;
    }
    const out: CapturedPacket[] = [];
    let pos = 0;
    while (pos < merged.length) {
      let opcode = decodeCipher.decodeOpcodeByte(merged[pos++] ?? 0);
      if (opcode >= 128) {
        opcode = ((opcode - 128) << 8) + decodeCipher.decodeOpcodeByte(merged[pos++] ?? 0);
      }
      const declared = SERVER_PACKET_SIZES.get(opcode) ?? 0;
      let size = declared;
      if (declared === -1) {
        size = merged[pos++] ?? 0;
      } else if (declared === -2) {
        size = ((merged[pos++] ?? 0) << 8) | (merged[pos++] ?? 0);
      }
      out.push({ opcode, body: merged.slice(pos, pos + size) });
      pos += size;
    }
    return out;
  };

  const session = new GameSession({
    playerIndex: 1,
    profile,
    scene: new Scene(new Map()),
    encodeCipher: new IsaacCipher(seed.map((w) => (w + 50) >>> 0)),
    decodeCipher: new IsaacCipher(seed),
    frameStyle: "fixed",
    write: (data) => {
      freshChunks.push(data);
    },
    close: () => {},
    logger: createTestLogger(),
  });
  session.sendLoginBurst();
  const initialFirst = freshChunks.shift();
  const restAfterInfo = initialFirst === undefined ? [] : [initialFirst.slice(10), ...freshChunks];
  freshChunks.length = 0;
  decodeRaw(restAfterInfo);

  const clientState: ClientSimState = {
    x: session.x,
    z: session.z,
    plane: session.plane,
    baseX: session.scene.baseX,
    baseZ: session.scene.baseZ,
    skipFlag: 0,
  };

  return {
    session,
    drainPackets: (): CapturedPacket[] => decodeRaw(freshChunks.splice(0)),
    clientState,
  };
}

describe("PlayerMessenger unified chatbox and console delivery", () => {
  it("emits varbyte-safe MESSAGE_GAME packets for game chat and console columns", () => {
    const player = new Player({
      index: 1,
      username: "Tester",
      coord: { x: 3222, z: 3218, plane: 0 },
      appearance: createDefaultMaleAppearance("Tester"),
    });
    const scene = new Scene(new Map());

    player.messages.sendGame("You break the teleport tablet.");
    player.messages.console.columns(["tele", "tele <loc>", "Jump to coords"]);
    player.messages.console.table(["A", "B"], [["1", "2"]]);
    player.messages.console.print("x".repeat(480));

    let seq = 0;
    const emitted = encodePlayerEffects(player.drainEffects(), {
      frameStyle: "fixed",
      scene,
      nextSequence: () => {
        seq += 1;
        return seq;
      },
      rebuildScene: () => scene.rebuild(player.x, player.z, player.plane, true),
    });

    expect(emitted.every((p) => p.opcode === SERVER_OPCODES.MESSAGE)).toBe(true);
    expect(emitted.every((p) => p.body.length <= 255)).toBe(true);

    const first = decodeMessagePacket(emitted[0]?.body ?? new Uint8Array());
    expect(first).toEqual({
      kind: MESSAGE_KIND.GAME,
      sender: "",
      text: "You break the teleport tablet.",
    });

    const cols = decodeMessagePacket(emitted[1]?.body ?? new Uint8Array());
    expect(cols.kind).toBe(MESSAGE_KIND.CONSOLE);
    expect(cols.text).toBe(
      `tele${CONSOLE_COLUMN_SEPARATOR}tele <loc>${CONSOLE_COLUMN_SEPARATOR}Jump to coords`,
    );
    expect(emitted.length).toBeGreaterThanOrEqual(6);
  });
});

describe("TeleportController and GameSession unified teleportation timelines", () => {
  it("executes authentic teletab (tablet) multi-tick sequence with synth sound, crouch, GPI delta, and movement lock", () => {
    const { session, drainPackets, clientState } = createSessionHarness();
    expect(session.player.privileges.rights).toBe(createPlayerPrivileges(2, 0).rights);
    expect(session.player.isJagexMod()).toBe(true);

    const started = session.teleport({ x: 3212, z: 3424, plane: 0 }, TELEPORT_STYLES.tablet);
    expect(started).toBe(true);
    expect(session.isTeleporting).toBe(true);
    expect(session.teleport({ x: 3222, z: 3218, plane: 0 }, TELEPORT_STYLES.instant)).toBe(false);

    const soundPackets = drainPackets();
    expect(soundPackets.map((p) => p.opcode)).toEqual([SERVER_OPCODES.SYNTH_SOUND]);
    const soundBuf = new PacketBuffer(soundPackets[0]?.body ?? new Uint8Array());
    expect(soundBuf.g2()).toBe(965);
    expect(soundBuf.g1()).toBe(1);
    expect(soundBuf.g2()).toBe(0);
    expect(soundBuf.g1()).toBe(255);

    session.tick();
    const tick0 = drainPackets();
    const gpi0 = decodeClientGpiTick(tick0.at(-1)?.body ?? new Uint8Array(), clientState);
    expect(gpi0.anim).toEqual({ id: 9597, delay: 0 });
    expect(gpi0.spotAnim1).toEqual({ id: 1680, height: 0, delay: 0, rotation: 0 });
    expect(session.isTeleporting).toBe(true);

    session.tick();
    decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);

    session.tick();
    const gpi2 = decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);
    expect(gpi2.anim).toEqual({ id: 9598, delay: 0 });

    session.tick();
    decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);

    session.tick();
    const tick4 = drainPackets();
    expect(tick4.some((p) => p.opcode === SERVER_OPCODES.REBUILD_NORMAL)).toBe(true);
    clientState.baseX = session.scene.baseX;
    clientState.baseZ = session.scene.baseZ;
    const gpi4 = decodeClientGpiTick(tick4.at(-1)?.body ?? new Uint8Array(), clientState);
    expect(gpi4.x).toBe(3212);
    expect(gpi4.z).toBe(3424);
    expect(gpi4.movedViaTeleport).toBe(true);
    expect(gpi4.tempMoveType).toBe(MOVE_TYPE.TELEPORT);
    expect(gpi4.anim).toEqual({ id: -1, delay: 0 });
    expect(session.isTeleporting).toBe(false);
  });

  it("executes standard spellbook teleport with matched departure (8939/1576) and arrival (8941/1577)", () => {
    const { session, drainPackets, clientState } = createSessionHarness();
    expect(session.teleport({ x: 2964, z: 3378, plane: 0 }, TELEPORT_STYLES.standard)).toBe(true);

    const soundPkts = drainPackets();
    expect(new PacketBuffer(soundPkts[0]?.body ?? new Uint8Array()).g2()).toBe(200);

    session.tick();
    const gpi0 = decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);
    expect(gpi0.anim).toEqual({ id: 8939, delay: 0 });
    expect(gpi0.spotAnim1).toEqual({ id: 1576, height: 0, delay: 0, rotation: 0 });

    session.tick();
    decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);
    session.tick();
    decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);

    session.tick();
    const tick3 = drainPackets();
    expect(tick3.some((p) => p.opcode === SERVER_OPCODES.REBUILD_NORMAL)).toBe(true);
    clientState.baseX = session.scene.baseX;
    clientState.baseZ = session.scene.baseZ;
    const gpi3 = decodeClientGpiTick(tick3.at(-1)?.body ?? new Uint8Array(), clientState);
    expect(gpi3.x).toBe(2964);
    expect(gpi3.z).toBe(3378);
    expect(gpi3.movedViaTeleport).toBe(true);
    expect(gpi3.anim).toEqual({ id: 8941, delay: 0 });
    expect(gpi3.spotAnim1).toEqual({ id: 1577, height: 0, delay: 0, rotation: 0 });
    expect(session.isTeleporting).toBe(true);

    session.tick();
    decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);
    session.tick();
    decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);
    expect(session.isTeleporting).toBe(false);
  });
});
