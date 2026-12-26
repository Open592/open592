import { PacketBuffer } from "./packetBuffer.ts";

/** Decoded wire payload of inbound {@code ClientProt.CLIENT_CHEAT} (opcode 78). */
export interface ClientCheatPacket {
  /** True when triggered by a JMod modifier shortcut (Ctrl+Shift+Click, World Map Ctrl+Click, Ctrl+Shift+Wheel). */
  readonly fromShortcut: boolean;
  /** Raw untrimmed CP1252 command string received on the wire. */
  readonly raw: string;
}

/** Decodes a {@code ClientProt.CLIENT_CHEAT} (opcode 78) wire payload. */
export function decodeClientCheat(body: Uint8Array): ClientCheatPacket {
  const buf = new PacketBuffer(body);
  const fromShortcut = buf.g1() === 1;
  const raw = buf.gjstr();
  return { fromShortcut, raw };
}
