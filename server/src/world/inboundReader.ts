import type { IsaacCipher } from "../engine/isaacCipher.ts";
import { CLIENT_PACKET_SIZES } from "../engine/opcodes.ts";

/** Deciphered client-to-server game packet frame. */
export interface InboundPacket {
  /** Deciphered revision-592 client opcode (0..81). */
  readonly opcode: number;
  /** Exact payload bytes matching {@link CLIENT_PACKET_SIZES}. */
  readonly body: Uint8Array;
}

/** Stateful framer deciphering client-to-server ISAAC opcodes and exact packet lengths. */
export class InboundPacketReader {
  readonly #cipher: IsaacCipher;
  #buffer: Uint8Array = new Uint8Array(0);
  #pendingOpcode: number | undefined;
  #awaitingLength = false;
  #neededBytes = -1;

  /** Creates a client stream framer keyed with the session's inbound ISAAC cipher. */
  constructor(decodeCipher: IsaacCipher) {
    this.#cipher = decodeCipher;
  }

  /** Appends incoming TCP bytes and extracts all complete client packets in arrival order. */
  feed(chunk: Uint8Array): InboundPacket[] {
    if (chunk.length > 0) {
      const merged = new Uint8Array(this.#buffer.length + chunk.length);
      merged.set(this.#buffer, 0);
      merged.set(chunk, this.#buffer.length);
      this.#buffer = merged;
    }

    const packets: InboundPacket[] = [];
    let offset = 0;

    while (offset <= this.#buffer.length) {
      if (this.#pendingOpcode === undefined) {
        if (offset >= this.#buffer.length) {
          break;
        }
        const encoded = this.#buffer[offset] ?? 0;
        offset += 1;
        const opcode = this.#cipher.decodeOpcodeByte(encoded);
        const declaredSize = CLIENT_PACKET_SIZES.get(opcode);
        if (declaredSize === undefined) {
          throw new Error(
            `Unknown client opcode ${opcode}; inbound ISAAC cipher has desynchronized`,
          );
        }
        this.#pendingOpcode = opcode;
        this.#awaitingLength = declaredSize === -1;
        this.#neededBytes = declaredSize === -1 ? -1 : declaredSize;
      }

      if (this.#awaitingLength) {
        if (offset >= this.#buffer.length) {
          break;
        }
        this.#neededBytes = this.#buffer[offset] ?? 0;
        offset += 1;
        this.#awaitingLength = false;
      }

      if (offset + this.#neededBytes > this.#buffer.length) {
        break;
      }
      const body = this.#buffer.slice(offset, offset + this.#neededBytes);
      offset += this.#neededBytes;
      packets.push({ opcode: this.#pendingOpcode, body });
      this.#pendingOpcode = undefined;
    }

    if (offset > 0) {
      this.#buffer = this.#buffer.slice(offset);
    }
    return packets;
  }
}
