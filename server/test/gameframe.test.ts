import { Logger, MemorySink } from "@open592/logging";
import { describe, expect, it } from "vitest";

import { IsaacCipher } from "../src/engine/isaacCipher.ts";
import { CLIENT_OPCODES, SERVER_OPCODES, SERVER_PACKET_SIZES } from "../src/engine/opcodes.ts";
import { PacketBuffer } from "../src/engine/packetBuffer.ts";
import {
  frameStyleFromDisplayMode,
  GAMEFRAME_INTERFACES,
  panelHideRulesForStyle,
  subInterfacesForStyle,
} from "../src/world/gameframe.ts";
import { GameSession } from "../src/world/gameSession.ts";
import { resolveGameframeButtonAction } from "../src/world/gameSessionHelpers.ts";
import { createDefaultProfile } from "../src/world/playerProfile.ts";
import { WorldState } from "../src/world/worldState.ts";

function decodeServerPackets(
  raw: Uint8Array,
  cipher: IsaacCipher,
): Array<{ readonly opcode: number; readonly body: Uint8Array }> {
  const packets: Array<{ readonly opcode: number; readonly body: Uint8Array }> = [];
  let offset = 0;
  while (offset < raw.length) {
    const first = raw[offset] ?? 0;
    offset += 1;
    let opcode = cipher.decodeOpcodeByte(first);
    if (opcode >= 128) {
      const second = raw[offset] ?? 0;
      offset += 1;
      opcode = ((opcode - 128) << 8) + cipher.decodeOpcodeByte(second);
    }
    const declared = SERVER_PACKET_SIZES.get(opcode);
    if (declared === undefined) {
      throw new Error(`Unexpected server opcode ${opcode}`);
    }
    let size = declared;
    if (declared === -1) {
      size = raw[offset] ?? 0;
      offset += 1;
    } else if (declared === -2) {
      size = ((raw[offset] ?? 0) << 8) | (raw[offset + 1] ?? 0);
      offset += 2;
    }
    packets.push({ opcode, body: raw.slice(offset, offset + size) });
    offset += size;
  }
  return packets;
}

describe("Revision-592 gameframe placements and WINDOW_STATUS switching", () => {
  it("opens chatframe 752, chatdefault 137 in 752:9, and status icons 745 in both styles", () => {
    expect(CLIENT_OPCODES.WINDOW_STATUS).toBe(58);
    expect(frameStyleFromDisplayMode(1)).toBe("fixed");
    expect(frameStyleFromDisplayMode(2)).toBe("resizable");
    expect(frameStyleFromDisplayMode(3)).toBe("resizable");

    const fixed = subInterfacesForStyle("fixed");
    expect(fixed).toContainEqual({
      parent: 548,
      component: 143,
      interfaceId: 752,
      label: "chatframe",
    });
    expect(fixed).toContainEqual({
      parent: 752,
      component: 9,
      interfaceId: 137,
      label: "chatdefault",
    });
    expect(fixed).toContainEqual({
      parent: 548,
      component: 12,
      interfaceId: 745,
      label: "status-icons",
    });

    const resizable = subInterfacesForStyle("resizable");
    expect(resizable).toContainEqual({
      parent: 746,
      component: 18,
      interfaceId: 752,
      label: "chatframe",
    });
    expect(resizable).toContainEqual({
      parent: 752,
      component: 9,
      interfaceId: 137,
      label: "chatdefault",
    });
    expect(resizable).toContainEqual({
      parent: 746,
      component: 11,
      interfaceId: 745,
      label: "status-icons",
    });

    expect(panelHideRulesForStyle("fixed").some((rule) => rule.interfaceId === 752)).toBe(false);
    expect(panelHideRulesForStyle("resizable").some((rule) => rule.interfaceId === 752)).toBe(
      false,
    );
  });

  it("reconciles Fixed <-> Resizable gameframes on inbound WINDOW_STATUS (opcode 58)", () => {
    const keys: readonly [number, number, number, number] = [11, 22, 33, 44];
    const serverDecode = new IsaacCipher(keys);
    const serverEncode = new IsaacCipher(keys.map((v) => (v + 50) >>> 0));
    const clientEncode = new IsaacCipher(keys);
    const clientDecode = new IsaacCipher(keys.map((v) => (v + 50) >>> 0));
    const chunks: Uint8Array[] = [];

    const world = new WorldState({ xteaKeys: new Map() });
    const session = new GameSession({
      playerIndex: 1,
      profile: createDefaultProfile("tester"),
      scene: world.createScene(),
      encodeCipher: serverEncode,
      decodeCipher: serverDecode,
      frameStyle: "fixed",
      write: (data: Uint8Array): void => {
        chunks.push(data);
      },
      close: (): void => {},
      logger: new Logger("server-test", "test", "fatal", {}, [new MemorySink()]),
    });

    session.sendLoginBurst();
    const loginBytes = Buffer.concat(chunks);
    decodeServerPackets(loginBytes.subarray(10), clientDecode);
    chunks.length = 0;

    const toResizable = Buffer.concat([
      clientEncode.encodeOpcode(CLIENT_OPCODES.WINDOW_STATUS),
      new PacketBuffer().p1(2).p2(1024).p2(768).p1(0).toUint8Array(),
    ]);
    session.handleData(toResizable);
    const resizablePackets = decodeServerPackets(Buffer.concat(chunks), clientDecode);
    const resizableTop = resizablePackets.find((pkt) => pkt.opcode === SERVER_OPCODES.IF_OPENTOP);
    expect(resizableTop).toBeDefined();
    const resBuf = new PacketBuffer(resizableTop?.body ?? new Uint8Array());
    expect(resBuf.g1()).toBe(2);
    resBuf.g2Alt1();
    expect(resBuf.g2Alt1()).toBe(GAMEFRAME_INTERFACES.RESIZABLE);
    chunks.length = 0;

    const toFixed = Buffer.concat([
      clientEncode.encodeOpcode(CLIENT_OPCODES.WINDOW_STATUS),
      new PacketBuffer().p1(1).p2(765).p2(503).p1(0).toUint8Array(),
    ]);
    session.handleData(toFixed);
    const fixedPackets = decodeServerPackets(Buffer.concat(chunks), clientDecode);
    const fixedTop = fixedPackets.find((pkt) => pkt.opcode === SERVER_OPCODES.IF_OPENTOP);
    expect(fixedTop).toBeDefined();
    const fixBuf = new PacketBuffer(fixedTop?.body ?? new Uint8Array());
    expect(fixBuf.g1()).toBe(2);
    fixBuf.g2Alt1();
    expect(fixBuf.g2Alt1()).toBe(GAMEFRAME_INTERFACES.FIXED);
  });

  it("opens and closes Graphics Settings (742) and Audio Options (743) in modal slots", () => {
    let seq = 0;
    const nextSeq = (): number => {
      seq += 1;
      return seq;
    };
    const gfxFixed = resolveGameframeButtonAction(261, 16, 1, "fixed", 0, nextSeq);
    expect(gfxFixed.kind).toBe("packets");
    if (gfxFixed.kind === "packets") {
      expect(gfxFixed.packets[0]?.opcode).toBe(SERVER_OPCODES.IF_OPENSUB);
      const buf = new PacketBuffer(gfxFixed.packets[0]?.body ?? new Uint8Array());
      expect(buf.g1Alt3()).toBe(0);
      buf.g2Alt2();
      expect(buf.g4()).toBe((548 << 16) | 16);
      expect(buf.g2Alt1()).toBe(742);
    }

    const audioResizable = resolveGameframeButtonAction(261, 18, 1, "resizable", 0, nextSeq);
    expect(audioResizable.kind).toBe("packets");
    if (audioResizable.kind === "packets") {
      const buf = new PacketBuffer(audioResizable.packets[0]?.body ?? new Uint8Array());
      expect(buf.g1Alt3()).toBe(0);
      buf.g2Alt2();
      expect(buf.g4()).toBe((746 << 16) | 8);
      expect(buf.g2Alt1()).toBe(743);
    }

    const closeGfx = resolveGameframeButtonAction(742, 49, 1, "resizable", 0, nextSeq);
    expect(closeGfx.kind).toBe("packets");
    if (closeGfx.kind === "packets") {
      expect(closeGfx.packets[0]?.opcode).toBe(SERVER_OPCODES.IF_CLOSESUB);
      const buf = new PacketBuffer(closeGfx.packets[0]?.body ?? new Uint8Array());
      buf.g2();
      expect(buf.g4()).toBe((746 << 16) | 8);
    }
  });
});
