const BASE37_ALPHABET = "_abcdefghijklmnopqrstuvwxyz0123456789";
const BASE37_MAX_ACCUM = 177_917_621_779_460_413n;
const BASE37_MAX_VALUE = 6_582_952_005_840_035_281n;

/** Encodes a username string into Jagex Base37 (up to 12 alphanumeric/underscore characters). */
export function encodeBase37(name: string): bigint {
  let result = 0n;
  for (const ch of name) {
    const code = ch.codePointAt(0) ?? 0;
    result *= 37n;
    if (code >= 65 && code <= 90) {
      result += BigInt(code - 64);
    } else if (code >= 97 && code <= 122) {
      result += BigInt(code - 96);
    } else if (code >= 48 && code <= 57) {
      result += BigInt(code - 21);
    }
    if (result >= BASE37_MAX_ACCUM) {
      break;
    }
  }
  while (result !== 0n && result % 37n === 0n) {
    result /= 37n;
  }
  return result;
}

/** Decodes a Jagex Base37 integer back into a lowercase username string. */
export function decodeBase37(value: bigint): string {
  if (value <= 0n || value >= BASE37_MAX_VALUE || value % 37n === 0n) {
    return "";
  }
  const chars: string[] = [];
  let remaining = value;
  while (remaining !== 0n) {
    const prev = remaining;
    remaining /= 37n;
    const index = Number(prev - remaining * 37n);
    chars.push(BASE37_ALPHABET.charAt(index));
  }
  chars.reverse();
  return chars.join("");
}

/** MSB-first bit writer matching the client's {@code ISAACPacket} bit access mode. */
export class BitWriter {
  #buf: Uint8Array;
  #bitPos = 0;

  /** Creates a new bit writer with an optional initial byte capacity. */
  constructor(initialBytes = 64) {
    this.#buf = new Uint8Array(Math.max(16, initialBytes));
  }

  /** Current bit position from the start of the buffer. */
  get bitPosition(): number {
    return this.#bitPos;
  }

  /** Writes the lowest {@code count} bits of {@code value}, MSB-first. */
  writeBits(value: number, count: number): void {
    const endByte = Math.trunc((this.#bitPos + count + 7) / 8);
    this.#ensureByteCapacity(endByte);
    for (let shift = count - 1; shift >= 0; shift -= 1) {
      if (((value >>> shift) & 1) !== 0) {
        const byteIndex = this.#bitPos >>> 3;
        const bitInByte = 7 - (this.#bitPos & 7);
        const current = this.#buf[byteIndex] ?? 0;
        this.#buf[byteIndex] = current | (1 << bitInByte);
      }
      this.#bitPos += 1;
    }
  }

  /** Advances the cursor to the next whole byte boundary. */
  byteAlign(): void {
    if ((this.#bitPos & 7) !== 0) {
      this.#bitPos = (this.#bitPos + 7) & ~7;
      this.#ensureByteCapacity(this.#bitPos >>> 3);
    }
  }

  /** Byte-aligns and returns an exact copy of the written bytes. */
  toUint8Array(): Uint8Array {
    this.byteAlign();
    return this.#buf.slice(0, this.#bitPos >>> 3);
  }

  #ensureByteCapacity(bytesNeeded: number): void {
    if (bytesNeeded <= this.#buf.length) {
      return;
    }
    let nextCapacity = this.#buf.length * 2;
    while (nextCapacity < bytesNeeded) {
      nextCapacity *= 2;
    }
    const grown = new Uint8Array(nextCapacity);
    grown.set(this.#buf);
    this.#buf = grown;
  }
}

/** MSB-first bit reader matching {@code ISAACPacket.method1143} for round-trip decoding. */
export class BitReader {
  readonly #data: Uint8Array;
  #bitPos: number;

  /** Creates a bit reader over {@code data} starting at {@code bitPosition}. */
  constructor(data: Uint8Array, bitPosition = 0) {
    this.#data = data;
    this.#bitPos = bitPosition;
  }

  /** Current bit position from the start of the buffer. */
  get bitPosition(): number {
    return this.#bitPos;
  }

  /** Reads {@code count} bits MSB-first as an unsigned 32-bit integer. */
  readBits(count: number): number {
    let value = 0;
    for (let i = 0; i < count; i += 1) {
      const byteIndex = this.#bitPos >>> 3;
      if (byteIndex >= this.#data.length) {
        throw new RangeError("BitReader underflow");
      }
      const byte = this.#data[byteIndex] ?? 0;
      const bit = (byte >>> (7 - (this.#bitPos & 7))) & 1;
      value = ((value << 1) | bit) >>> 0;
      this.#bitPos += 1;
    }
    return value;
  }

  /** Advances to the next whole byte boundary and returns the resulting byte offset. */
  byteAlign(): number {
    this.#bitPos = (this.#bitPos + 7) & ~7;
    return this.#bitPos >>> 3;
  }
}
