import { describe, expect, it } from "vitest";

import { Logger, MemorySink } from "@open592/logging";
import {
  CLIENT_OPCODES,
  IsaacCipher,
  MESSAGE_KIND,
  PacketBuffer,
  SERVER_OPCODES,
  SERVER_PACKET_SIZES,
  STAFF_RIGHTS,
} from "@open592/protocol";

import {
  CLIENT_PREFIX_TRAPS,
  DevCommandRegistry,
  createDefaultDevCommandRegistry,
  findClientPrefixTrap,
  parseCommandInput,
  parseTeleportTarget,
} from "../src/world/devTools/index.ts";
import { GameSession } from "../src/world/gameSession.ts";
import { createDefaultProfile } from "../src/world/playerProfile.ts";
import { WorldState } from "../src/world/worldState.ts";

interface DecodedPacket {
  readonly opcode: number;
  readonly body: Uint8Array;
}

function createTestLogger(): Logger {
  return new Logger("devtools-test", "test", "fatal", {}, [new MemorySink()]);
}

function buildClientCheatFrame(
  cipher: IsaacCipher,
  command: string,
  fromShortcut = false,
): Uint8Array {
  const payload = new PacketBuffer()
    .p1(fromShortcut ? 1 : 0)
    .pjstr(command)
    .toUint8Array();
  const opcodeBytes = cipher.encodeOpcode(CLIENT_OPCODES.CLIENT_CHEAT);
  const out = new Uint8Array(opcodeBytes.length + 1 + payload.length);
  out.set(opcodeBytes, 0);
  out[opcodeBytes.length] = payload.length & 0xff;
  out.set(payload, opcodeBytes.length + 1);
  return out;
}

function createCommandHarness(rights: number): {
  readonly world: WorldState;
  readonly session: GameSession;
  readonly sendCheat: (command: string, fromShortcut?: boolean) => DecodedPacket[];
  readonly consoleLines: (packets: readonly DecodedPacket[]) => string[];
} {
  const seed = [5, 6, 7, 8] as const;
  const world = new WorldState({ xteaKeys: new Map() });
  const rawChunks: Uint8Array[] = [];
  const clientEncodeCipher = new IsaacCipher(seed);
  const clientDecodeCipher = new IsaacCipher(seed.map((w) => (w + 50) >>> 0));

  const session = new GameSession({
    playerIndex: 1,
    profile: { ...createDefaultProfile("JMod"), rights },
    scene: world.createScene(),
    world,
    encodeCipher: new IsaacCipher(seed.map((w) => (w + 50) >>> 0)),
    decodeCipher: new IsaacCipher(seed),
    frameStyle: "fixed",
    write: (data) => {
      rawChunks.push(data);
    },
    close: () => {},
    logger: createTestLogger(),
  });
  world.registerSession(session);
  session.sendLoginBurst();

  const decodeAll = (chunks: Uint8Array[]): DecodedPacket[] => {
    const merged = new Uint8Array(chunks.reduce((acc, c) => acc + c.length, 0));
    let off = 0;
    for (const c of chunks) {
      merged.set(c, off);
      off += c.length;
    }
    const packets: DecodedPacket[] = [];
    let pos = 0;
    while (pos < merged.length) {
      let opcode = clientDecodeCipher.decodeOpcodeByte(merged[pos++] ?? 0);
      if (opcode >= 128) {
        opcode = ((opcode - 128) << 8) + clientDecodeCipher.decodeOpcodeByte(merged[pos++] ?? 0);
      }
      const declared = SERVER_PACKET_SIZES.get(opcode) ?? 0;
      let size = declared;
      if (declared === -1) {
        size = merged[pos++] ?? 0;
      } else if (declared === -2) {
        size = ((merged[pos++] ?? 0) << 8) | (merged[pos++] ?? 0);
      }
      packets.push({ opcode, body: merged.slice(pos, pos + size) });
      pos += size;
    }
    return packets;
  };

  const first = rawChunks.shift();
  const loginBurst = first === undefined ? [] : [first.slice(10), ...rawChunks];
  rawChunks.length = 0;
  decodeAll(loginBurst);

  return {
    world,
    session,
    sendCheat: (command: string, fromShortcut = false): DecodedPacket[] => {
      session.handleData(buildClientCheatFrame(clientEncodeCipher, command, fromShortcut));
      return decodeAll(rawChunks.splice(0));
    },
    consoleLines: (packets: readonly DecodedPacket[]): string[] => {
      const lines: string[] = [];
      for (const pkt of packets) {
        if (pkt.opcode !== SERVER_OPCODES.MESSAGE) {
          continue;
        }
        const buf = new PacketBuffer(pkt.body);
        const kind = buf.gSmart1Or2();
        buf.g4();
        const flags = buf.g1();
        if ((flags & 1) === 1) {
          buf.gjstr();
        }
        const text = buf.gjstr();
        if (kind === MESSAGE_KIND.CONSOLE) {
          lines.push(text);
        }
      }
      return lines;
    },
  };
}

describe("DevCommandRegistry and built-in server commands", () => {
  it("tokenizes command strings, detects all 16 client startsWith prefix traps, and parses tele targets", () => {
    expect(parseCommandInput("  Tele  Varrock   tablet ")).toEqual({
      command: "tele",
      args: ["Varrock", "tablet"],
    });
    expect(parseCommandInput("   ")).toEqual({ command: "", args: [] });

    expect(CLIENT_PREFIX_TRAPS.length).toBe(16);
    expect(findClientPrefixTrap("pcoords")).toBe("pc");
    expect(findClientPrefixTrap("mchelp")).toBe("mc");
    expect(findClientPrefixTrap("bloomtest")).toBe("bloom");
    expect(findClientPrefixTrap("tele")).toBeUndefined();
    expect(findClientPrefixTrap("help")).toBeUndefined();

    expect(parseTeleportTarget(["0,50,50,22,18"])).toEqual({
      x: 3222,
      z: 3218,
      plane: 0,
      consumedArgs: 1,
    });
    expect(parseTeleportTarget(["2,50,53,12,32", "tablet"])).toEqual({
      x: 3212,
      z: 3424,
      plane: 2,
      consumedArgs: 1,
    });
    expect(parseTeleportTarget(["3212", "3424"])).toEqual({
      x: 3212,
      z: 3424,
      plane: undefined,
      consumedArgs: 2,
    });
    expect(parseTeleportTarget(["3212", "3424", "1", "standard"])).toEqual({
      x: 3212,
      z: 3424,
      plane: 1,
      consumedArgs: 3,
    });
    expect(parseTeleportTarget(["0,50,50,64,18"])).toBeUndefined();
    expect(parseTeleportTarget(["3212", "3424", "4"])).toBeUndefined();
    expect(parseTeleportTarget(["varrock"])).toBeUndefined();
  });

  it("rejects commands colliding with client startsWith prefix traps", () => {
    const registry = new DevCommandRegistry();
    expect(() =>
      registry.register({
        name: "pcoords",
        category: "diagnostics",
        minRights: STAFF_RIGHTS.JAGEX_MOD,
        usage: "pcoords",
        summary: "Collides with client pc prefix",
        execute: () => {},
      }),
    ).toThrow(/startsWith\("pc"\)/u);
    expect(() => createDefaultDevCommandRegistry()).not.toThrow();
  });

  it("enforces single-path RBAC denying non-JMod players across all privileged commands", () => {
    const { session, sendCheat, consoleLines } = createCommandHarness(STAFF_RIGHTS.PLAYER);
    const packets = sendCheat("tele 3212 3424");
    expect(packets).toHaveLength(0);
    expect(consoleLines(packets)).toHaveLength(0);
    expect(session.x).toBe(3222);
    expect(session.z).toBe(3218);

    expect(sendCheat("help")).toHaveLength(0);
    expect(sendCheat("fps 50")).toHaveLength(0);
  });

  it("serves columnar help and help client output and ignores client fps fallthrough", () => {
    const { sendCheat, consoleLines } = createCommandHarness(STAFF_RIGHTS.JAGEX_MOD);
    const helpLines = consoleLines(sendCheat("help"));
    expect(helpLines[0]).toBe("Command\bUsage\bSummary");
    expect(helpLines.some((line) => line.startsWith("tele\b"))).toBe(true);

    const clientLines = consoleLines(sendCheat("help client"));
    expect(clientLines[0]).toBe("Client Built-In / Shortcut\bBehavior");
    expect(clientLines.some((line) => line.includes("showcolmap"))).toBe(true);

    expect(sendCheat("fps 30")).toHaveLength(0);
  });

  it("handles 5-part shortcut teleports, landmarks, animated tele styles, and plane stepping", () => {
    const { session, sendCheat, consoleLines } = createCommandHarness(STAFF_RIGHTS.JAGEX_MOD);

    const shortcutPackets = sendCheat("tele 1,50,53,12,32", true);
    expect(consoleLines(shortcutPackets)).toHaveLength(0);
    expect(session.x).toBe(3212);
    expect(session.z).toBe(3424);
    expect(session.plane).toBe(1);

    const posLines = consoleLines(sendCheat("pos"));
    expect(posLines[0]).toContain("Abs: (3212, 3424, 1)");
    expect(posLines[0]).toContain("5-part: 1,50,53,12,32");

    sendCheat("up");
    expect(session.plane).toBe(2);
    sendCheat("down");
    expect(session.plane).toBe(1);

    const tabPackets = sendCheat("tele varrock tablet");
    expect(tabPackets.some((p) => p.opcode === SERVER_OPCODES.SYNTH_SOUND)).toBe(true);
    expect(session.isTeleporting).toBe(true);
  });

  it("mutates skills, varps, varbits, run energy, CS2 scripts, and DEBUG_SERVER_TRIGGERS", () => {
    const { session, sendCheat } = createCommandHarness(STAFF_RIGHTS.JAGEX_MOD);

    const statPackets = sendCheat("setstat attack 99");
    expect(statPackets.some((p) => p.opcode === SERVER_OPCODES.UPDATE_STAT)).toBe(true);
    expect(session.captureSnapshot().skills.find((s) => s.id === 0)?.level).toBe(99);

    const masterPackets = sendCheat("master");
    expect(masterPackets.filter((p) => p.opcode === SERVER_OPCODES.UPDATE_STAT)).toHaveLength(24);
    expect(session.player.appearance.combatLevel).toBe(138);

    const varpPackets = sendCheat("varp 173 1");
    expect(varpPackets.some((p) => p.opcode === SERVER_OPCODES.VARP_SMALL)).toBe(true);

    const varbitPackets = sendCheat("varbit 4280 2");
    expect(varbitPackets.some((p) => p.opcode === SERVER_OPCODES.VARBIT_SMALL)).toBe(true);

    const energyPackets = sendCheat("runenergy 42");
    expect(energyPackets.some((p) => p.opcode === SERVER_OPCODES.UPDATE_RUNENERGY)).toBe(true);
    expect(session.captureSnapshot().runEnergy).toBe(42);

    const cs2Packets = sendCheat("cs2 114 548 hello");
    expect(cs2Packets.some((p) => p.opcode === SERVER_OPCODES.RUNCLIENTSCRIPT)).toBe(true);

    const trigPackets = sendCheat("triggers 548 12 0x1e");
    expect(trigPackets.some((p) => p.opcode === SERVER_OPCODES.DEBUG_SERVER_TRIGGERS)).toBe(true);
  });
});
