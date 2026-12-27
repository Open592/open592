import { describe, expect, it } from "vitest";

import { performTeleport, populateSymbolsFromDataDir } from "@open592/content";
import { MOVE_TYPE, Player, World, createDefaultMaleAppearance, delay } from "@open592/engine";
import { Logger, MemorySink } from "@open592/logging";
import {
  CONSOLE_COLUMN_SEPARATOR,
  IsaacCipher,
  MESSAGE_KIND,
  PacketBuffer,
  SERVER_OPCODES,
  STAFF_RIGHTS,
  createPlayerPrivileges,
} from "@open592/protocol";

import { encodePlayerEffects } from "../src/world/effectEncoder.ts";
import { GameSession } from "../src/world/gameSession.ts";
import { createDefaultProfile } from "../src/world/playerProfile.ts";
import { Scene } from "../src/world/scene.ts";
import { decodeClientGpiTick } from "./helpers/clientGpiDecoder.ts";
import type { ClientSimState } from "./helpers/clientGpiDecoder.ts";
import { decodeServerFrames } from "./helpers/serverFrameDecoder.ts";
import type { CapturedServerPacket } from "./helpers/serverFrameDecoder.ts";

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
  readonly drainPackets: () => CapturedServerPacket[];
  readonly clientState: ClientSimState;
} {
  const seed = [11, 22, 33, 44] as const;
  const decodeCipher = new IsaacCipher(seed.map((w) => (w + 50) >>> 0));
  const freshChunks: Uint8Array[] = [];
  const session = new GameSession({
    playerIndex: 1,
    profile: { ...createDefaultProfile("Tester"), rights },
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
  const first = freshChunks.shift();
  decodeServerFrames(decodeCipher, first === undefined ? [] : [first.slice(10), ...freshChunks]);
  freshChunks.length = 0;
  return {
    session,
    drainPackets: (): CapturedServerPacket[] =>
      decodeServerFrames(decodeCipher, freshChunks.splice(0)),
    clientState: {
      x: session.x,
      z: session.z,
      plane: session.plane,
      baseX: session.scene.baseX,
      baseZ: session.scene.baseZ,
      skipFlag: 0,
    },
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

describe("Generator-based performTeleport and GameSession teleportation timelines", () => {
  it("executes authentic teletab (tablet) multi-tick sequence with break (9597), shrink into fire (4731), and destination arrival (9598)", () => {
    const { session, drainPackets, clientState } = createSessionHarness();
    expect(session.player.privileges.rights).toBe(createPlayerPrivileges(2, 0).rights);
    expect(session.player.isJagexMod()).toBe(true);

    const started = session.teleport({ x: 3212, z: 3424, plane: 0 }, "tablet");
    expect(started).toBe(true);
    expect(session.isTeleporting).toBe(true);
    expect(session.teleport({ x: 3222, z: 3218, plane: 0 }, "instant")).toBe(false);

    session.tick();
    const tick0 = drainPackets();
    const soundPkt = tick0.find((p) => p.opcode === SERVER_OPCODES.SYNTH_SOUND);
    expect(soundPkt).toBeDefined();
    const soundBuf = new PacketBuffer(soundPkt?.body ?? new Uint8Array());
    expect(soundBuf.g2()).toBe(965);
    expect(soundBuf.g1()).toBe(1);
    expect(soundBuf.g2()).toBe(0);
    expect(soundBuf.g1()).toBe(255);

    const gpi0 = decodeClientGpiTick(tick0.at(-1)?.body ?? new Uint8Array(), clientState);
    expect(gpi0.x).toBe(3222);
    expect(gpi0.z).toBe(3218);
    expect(gpi0.anim).toEqual({ id: 9597, delay: 0 });
    expect(gpi0.spotAnim1).toEqual({ id: 1680, height: 0, delay: 0, rotation: 0 });
    expect(session.isTeleporting).toBe(true);

    session.tick();
    const gpi1 = decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);
    expect(gpi1.x).toBe(3222);
    expect(gpi1.z).toBe(3218);
    expect(gpi1.anim).toEqual({ id: 4731, delay: 0 });

    session.tick();
    decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);

    session.tick();
    const tick3 = drainPackets();
    expect(tick3.some((p) => p.opcode === SERVER_OPCODES.REBUILD_NORMAL)).toBe(true);
    clientState.baseX = session.scene.baseX;
    clientState.baseZ = session.scene.baseZ;
    const gpi3 = decodeClientGpiTick(tick3.at(-1)?.body ?? new Uint8Array(), clientState);
    expect(gpi3.x).toBe(3212);
    expect(gpi3.z).toBe(3424);
    expect(gpi3.movedViaTeleport).toBe(true);
    expect(gpi3.tempMoveType).toBe(MOVE_TYPE.TELEPORT);
    expect(gpi3.anim).toEqual({ id: 9598, delay: 0 });
    expect(session.isTeleporting).toBe(true);

    session.tick();
    decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);

    session.tick();
    const tick5 = drainPackets();
    const gpi5 = decodeClientGpiTick(tick5.at(-1)?.body ?? new Uint8Array(), clientState);
    expect(gpi5.anim).toEqual({ id: -1, delay: 0 });
    expect(session.isTeleporting).toBe(false);
  });

  it("executes standard spellbook teleport with matched departure (8939/1576/200) and arrival (8941/1577)", () => {
    const { session, drainPackets, clientState } = createSessionHarness();
    expect(session.teleport({ x: 2964, z: 3378, plane: 0 }, "standard")).toBe(true);

    session.tick();
    const tick0 = drainPackets();
    const soundPkt = tick0.find((p) => p.opcode === SERVER_OPCODES.SYNTH_SOUND);
    expect(new PacketBuffer(soundPkt?.body ?? new Uint8Array()).g2()).toBe(200);
    const gpi0 = decodeClientGpiTick(tick0.at(-1)?.body ?? new Uint8Array(), clientState);
    expect(gpi0.anim).toEqual({ id: 8939, delay: 0 });
    expect(gpi0.spotAnim1).toEqual({ id: 1576, height: 0, delay: 0, rotation: 0 });

    const stepGpi = (): void => {
      session.tick();
      decodeClientGpiTick(drainPackets().at(-1)?.body ?? new Uint8Array(), clientState);
    };
    stepGpi();
    stepGpi();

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

    stepGpi();
    stepGpi();
    expect(session.isTeleporting).toBe(false);
  });

  it("enforces beforeTeleport vetoes, cost callbacks, and onTeleportLand hooks without leaking strong locks", () => {
    const world = new World();
    populateSymbolsFromDataDir(world.symbols);
    let teleblockActive = true;
    const landed: string[] = [];

    world.registerModule({
      id: "test.teleblock",
      register(content): void {
        content.beforeTeleport(({ player }) => {
          if (teleblockActive) {
            player.messages.sendGame("A magical force stops you from teleporting.");
            return false;
          }
          return true;
        });
        content.onTeleportLand(({ destination, style }) => {
          landed.push(`${style}:${destination.x},${destination.z}`);
        });
      },
    });

    const player = new Player({
      index: 1,
      username: "Mage",
      coord: { x: 3222, z: 3218, plane: 0 },
      appearance: createDefaultMaleAppearance("Mage"),
      symbols: world.symbols,
    });
    world.addPlayer(player);

    let consumed = 0;
    const onConsumeCost = (): boolean => {
      consumed += 1;
      return true;
    };
    const dest = { x: 3212, z: 3424, plane: 0 };
    expect(performTeleport(player, dest, "tablet", { onConsumeCost })).toBe(false);
    expect(consumed).toBe(0);
    expect(player.queue.isMovementLocked).toBe(false);
    expect(player.drainEffects().some((e) => e.kind === "message")).toBe(true);

    teleblockActive = false;
    let weakCancelled = false;
    player.queue.weak("idle_chop", function* () {
      try {
        yield delay(10);
      } finally {
        weakCancelled = true;
      }
    });
    world.tick();

    expect(performTeleport(player, dest, "tablet", { onConsumeCost })).toBe(true);
    expect(consumed).toBe(1);
    expect(weakCancelled).toBe(true);

    for (let i = 0; i < 6; i += 1) {
      world.tick();
    }
    expect(player.coord).toEqual(dest);
    expect(landed).toEqual(["tablet:3212,3424"]);
  });
});
