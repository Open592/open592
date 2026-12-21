import type { IsaacCipher } from "./isaacCipher.ts";
import { SERVER_PACKET_SIZES } from "./opcodes.ts";

/** Unframed server-to-client packet opcode and body pair. */
export interface ServerPacket {
  /** Revision-592 server-to-client opcode (0..109). */
  readonly opcode: number;
  /** Unframed packet payload bytes. */
  readonly body: Uint8Array;
}

/** Prefixes {@code body} with a single unsigned byte length (var-byte frame). */
export function frameVarByte(body: Uint8Array): Uint8Array {
  if (body.length > 0xff) {
    throw new RangeError(`Var-byte frame overflow: ${body.length} bytes`);
  }
  const framed = new Uint8Array(1 + body.length);
  framed[0] = body.length;
  framed.set(body, 1);
  return framed;
}

/** Prefixes {@code body} with a big-endian unsigned 16-bit length (var-short frame). */
export function frameVarShort(body: Uint8Array): Uint8Array {
  if (body.length > 0xffff) {
    throw new RangeError(`Var-short frame overflow: ${body.length} bytes`);
  }
  const framed = new Uint8Array(2 + body.length);
  framed[0] = (body.length >>> 8) & 0xff;
  framed[1] = body.length & 0xff;
  framed.set(body, 2);
  return framed;
}

/** Enciphers {@code packet.opcode} with ISAAC and applies its declared 592 length prefix. */
export function frameServerPacket(packet: ServerPacket, cipher: IsaacCipher): Uint8Array {
  const declaredSize = SERVER_PACKET_SIZES.get(packet.opcode);
  if (declaredSize === undefined) {
    throw new RangeError(`Unknown server packet opcode: ${packet.opcode}`);
  }
  const header = cipher.encodeOpcode(packet.opcode);
  let payload: Uint8Array;
  if (declaredSize === -1) {
    payload = frameVarByte(packet.body);
  } else if (declaredSize === -2) {
    payload = frameVarShort(packet.body);
  } else if (packet.body.length === declaredSize) {
    payload = packet.body;
  } else {
    throw new RangeError(
      `Opcode ${packet.opcode} expects ${declaredSize} bytes, got ${packet.body.length}`,
    );
  }
  const out = new Uint8Array(header.length + payload.length);
  out.set(header, 0);
  out.set(payload, header.length);
  return out;
}

/** Concatenates multiple byte buffers into a single contiguous {@link Uint8Array}. */
export function concatBytes(parts: readonly Uint8Array[]): Uint8Array {
  let total = 0;
  for (const part of parts) {
    total += part.length;
  }
  const out = new Uint8Array(total);
  let offset = 0;
  for (const part of parts) {
    out.set(part, offset);
    offset += part.length;
  }
  return out;
}
