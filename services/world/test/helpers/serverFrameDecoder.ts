import { SERVER_PACKET_SIZES } from "@open592/protocol";
import type { IsaacCipher } from "@open592/protocol";

/** Decoded outbound server packet frame captured from a {@link GameSession} test sink. */
export interface CapturedServerPacket {
  /** Decoded server opcode (1- or 2-byte ISAAC-decoded). */
  readonly opcode: number;
  /** Raw payload bytes following opcode and optional varbyte/varshort length prefix. */
  readonly body: Uint8Array;
}

/** Decodes concatenated ISAAC-framed server packet chunks emitted by a {@link GameSession}. */
export function decodeServerFrames(
  decodeCipher: IsaacCipher,
  chunks: Uint8Array[],
): CapturedServerPacket[] {
  const merged = new Uint8Array(chunks.reduce((acc, c) => acc + c.length, 0));
  let off = 0;
  for (const c of chunks) {
    merged.set(c, off);
    off += c.length;
  }
  const out: CapturedServerPacket[] = [];
  let pos = 0;
  while (pos < merged.length) {
    let op = decodeCipher.decodeOpcodeByte(merged[pos++] ?? 0);
    if (op >= 128) {
      op = ((op - 128) << 8) + decodeCipher.decodeOpcodeByte(merged[pos++] ?? 0);
    }
    const decl = SERVER_PACKET_SIZES.get(op) ?? 0;
    const size =
      decl === -1
        ? (merged[pos++] ?? 0)
        : decl === -2
          ? ((merged[pos++] ?? 0) << 8) | (merged[pos++] ?? 0)
          : decl;
    out.push({ opcode: op, body: merged.slice(pos, pos + size) });
    pos += size;
  }
  return out;
}
