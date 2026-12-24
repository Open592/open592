import { Logger, MemorySink } from "@open592/logging";
import { describe, expect, it } from "vitest";

import { IsaacCipher } from "../src/engine/isaacCipher.ts";
import { CLIENT_OPCODES, SERVER_OPCODES, SERVER_PACKET_SIZES } from "../src/engine/opcodes.ts";
import { PacketBuffer } from "../src/engine/packetBuffer.ts";
import { concatBytes } from "../src/engine/packetFraming.ts";
import { GAMEFRAME_INTERFACES } from "../src/world/gameframe.ts";
import { GameSession } from "../src/world/gameSession.ts";
import { createDefaultProfile, LUMBRIDGE_SPAWN } from "../src/world/playerProfile.ts";
import { Scene } from "../src/world/scene.ts";

interface DecodedPacket {
  readonly opcode: number;
  readonly body: Uint8Array;
}

function decodeFramedPackets(chunks: readonly Uint8Array[], cipher: IsaacCipher): DecodedPacket[] {
  const raw = concatBytes(chunks);
  const out: DecodedPacket[] = [];
  let pos = 0;
  while (pos < raw.length) {
    let opcode = cipher.decodeOpcodeByte(raw[pos] ?? 0);
    pos += 1;
    if (opcode >= 128) {
      opcode = ((opcode - 128) << 8) + cipher.decodeOpcodeByte(raw[pos] ?? 0);
      pos += 1;
    }
    const declared = SERVER_PACKET_SIZES.get(opcode);
    if (declared === undefined) {
      throw new Error(`Unknown server opcode ${opcode}`);
    }
    let size = declared;
    if (declared === -1) {
      size = raw[pos] ?? 0;
      pos += 1;
    } else if (declared === -2) {
      size = ((raw[pos] ?? 0) << 8) | (raw[pos + 1] ?? 0);
      pos += 2;
    }
    out.push({ opcode, body: raw.subarray(pos, pos + size) });
    pos += size;
  }
  return out;
}

function createSessionHarness(): {
  readonly session: GameSession;
  readonly scene: Scene;
  readonly clientEncode: IsaacCipher;
  readonly drainPackets: () => DecodedPacket[];
} {
  const seed = [0x1010_2020, 0x3030_4040, 0x5050_6060, 0x7070_8080];
  const serverSeed = seed.map((v) => (v + 50) >>> 0);
  const clientEncode = new IsaacCipher(seed);
  const clientDecode = new IsaacCipher(serverSeed);
  const outbound: Uint8Array[] = [];
  const scene = new Scene(new Map());
  const session = new GameSession({
    playerIndex: 1,
    profile: createDefaultProfile("runner"),
    scene,
    encodeCipher: new IsaacCipher(serverSeed),
    decodeCipher: new IsaacCipher(seed),
    frameStyle: "fixed",
    write: (data) => {
      outbound.push(data);
    },
    close: () => {
      throw new Error("Unexpected session close");
    },
    logger: new Logger("server-test", "test", "fatal", {}, [new MemorySink()]),
  });

  session.sendLoginBurst();
  const loginBytes = concatBytes(outbound);
  outbound.length = 0;
  decodeFramedPackets([loginBytes.subarray(10)], clientDecode);

  return {
    session,
    scene,
    clientEncode,
    drainPackets: () => {
      const drained = decodeFramedPackets(outbound, clientDecode);
      outbound.length = 0;
      return drained;
    },
  };
}

function sendWalkMinimap(
  session: GameSession,
  encode: IsaacCipher,
  targetX: number,
  targetZ: number,
): void {
  const op = encode.encodeOpcode(CLIENT_OPCODES.WALK_MINIMAP);
  const body = new PacketBuffer(18)
    .p1(1)
    .p2(targetX)
    .p2(targetZ)
    .pbytes(new Uint8Array(13))
    .toUint8Array();
  session.handleData(concatBytes([op, body]));
}

describe("GameSession minimap flag synchronization across scene rebuilds", () => {
  it("re-emits rebased MINIMAP_FLAG right after REBUILD_NORMAL while running and clears on rebuild-tick arrival", () => {
    const { session, scene, clientEncode, drainPackets } = createSessionHarness();

    const destX = LUMBRIDGE_SPAWN.x + 24;
    const destZ = LUMBRIDGE_SPAWN.z;
    const initialBaseX = scene.baseX;
    const initialBaseZ = scene.baseZ;

    sendWalkMinimap(session, clientEncode, destX, destZ);
    const routePackets = drainPackets();
    expect(routePackets.map((p) => p.opcode)).toEqual([SERVER_OPCODES.MINIMAP_FLAG]);
    const initialFlagBuf = new PacketBuffer(routePackets[0]?.body ?? new Uint8Array());
    expect([initialFlagBuf.g1(), initialFlagBuf.g1Alt2()]).toEqual([
      destX - initialBaseX,
      destZ - initialBaseZ,
    ]);

    let sawRebuildRebase = false;
    let sawArrivalClear = false;
    for (let tick = 0; tick < 20; tick += 1) {
      session.tick();
      const tickPackets = drainPackets();
      const rebuildIdx = tickPackets.findIndex((p) => p.opcode === SERVER_OPCODES.REBUILD_NORMAL);
      if (rebuildIdx >= 0) {
        const rebasedFlag = tickPackets[rebuildIdx + 1];
        expect(rebasedFlag?.opcode).toBe(SERVER_OPCODES.MINIMAP_FLAG);
        const flagBuf = new PacketBuffer(rebasedFlag?.body ?? new Uint8Array());
        expect([flagBuf.g1(), flagBuf.g1Alt2()]).toEqual([
          destX - scene.baseX,
          destZ - scene.baseZ,
        ]);
        expect(tickPackets[rebuildIdx + 2]?.opcode).toBe(SERVER_OPCODES.PLAYER_INFO);
        sawRebuildRebase = true;
      } else {
        const clearPkt = tickPackets.find((p) => p.opcode === SERVER_OPCODES.MINIMAP_FLAG);
        if (clearPkt !== undefined) {
          const clearBuf = new PacketBuffer(clearPkt.body);
          expect([clearBuf.g1(), clearBuf.g1Alt2()]).toEqual([255, 255]);
          sawArrivalClear = true;
          break;
        }
      }
    }

    expect(sawRebuildRebase).toBe(true);
    expect(sawArrivalClear).toBe(true);
    expect(scene.baseX).toBeGreaterThan(initialBaseX);

    const exactRebuildX = ((destX >>> 3) + 3) * 8;
    sendWalkMinimap(session, clientEncode, exactRebuildX, destZ);
    expect(drainPackets().map((p) => p.opcode)).toEqual([SERVER_OPCODES.MINIMAP_FLAG]);

    let sawRebuildThenClear = false;
    for (let tick = 0; tick < 20; tick += 1) {
      session.tick();
      const tickPackets = drainPackets();
      const rebuildIdx = tickPackets.findIndex((p) => p.opcode === SERVER_OPCODES.REBUILD_NORMAL);
      if (rebuildIdx >= 0) {
        const clearPkt = tickPackets[rebuildIdx + 1];
        expect(clearPkt?.opcode).toBe(SERVER_OPCODES.MINIMAP_FLAG);
        const clearBuf = new PacketBuffer(clearPkt?.body ?? new Uint8Array());
        expect([clearBuf.g1(), clearBuf.g1Alt2()]).toEqual([255, 255]);
        expect(tickPackets[rebuildIdx + 2]?.opcode).toBe(SERVER_OPCODES.PLAYER_INFO);
        sawRebuildThenClear = true;
        break;
      }
    }
    expect(sawRebuildThenClear).toBe(true);
  });

  it("re-emits MINIMAP_FLAG after restore_frame REBUILD_NORMAL when closing world map mid-walk", () => {
    const { session, scene, clientEncode, drainPackets } = createSessionHarness();
    const destX = LUMBRIDGE_SPAWN.x + 10;
    const destZ = LUMBRIDGE_SPAWN.z;

    sendWalkMinimap(session, clientEncode, destX, destZ);
    drainPackets();

    const closeOp = clientEncode.encodeOpcode(6);
    const closeBody = new PacketBuffer(8)
      .p4((GAMEFRAME_INTERFACES.WORLD_MAP << 16) | 47)
      .p2(0xffff)
      .p2(0xffff)
      .toUint8Array();
    session.handleData(concatBytes([closeOp, closeBody]));

    const packets = drainPackets();
    expect(packets[0]?.opcode).toBe(SERVER_OPCODES.REBUILD_NORMAL);
    expect(packets[1]?.opcode).toBe(SERVER_OPCODES.MINIMAP_FLAG);
    const flagBuf = new PacketBuffer(packets[1]?.body ?? new Uint8Array());
    expect([flagBuf.g1(), flagBuf.g1Alt2()]).toEqual([destX - scene.baseX, destZ - scene.baseZ]);
  });
});
