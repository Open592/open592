import { decodeCp1252, encodeCp1252 } from "./cp1252.ts";

/** Revision-592 big-endian byte buffer supporting Jagex obfuscated field encodings. */
export class PacketBuffer {
  #buf: Uint8Array;
  #writePos: number;
  #readPos: number;

  /** Creates a packet buffer backed by existing bytes (for reading) or an initial capacity. */
  constructor(initial?: Uint8Array | number) {
    if (initial instanceof Uint8Array) {
      this.#buf = new Uint8Array(initial);
      this.#writePos = initial.length;
      this.#readPos = 0;
    } else {
      const capacity = initial !== undefined && initial > 0 ? initial : 64;
      this.#buf = new Uint8Array(capacity);
      this.#writePos = 0;
      this.#readPos = 0;
    }
  }

  /** Current byte length of written or wrapped data. */
  get length(): number {
    return this.#writePos;
  }

  /** Current read cursor offset in bytes. */
  get position(): number {
    return this.#readPos;
  }

  /** Updates the read cursor offset in bytes. */
  set position(next: number) {
    if (next < 0 || next > this.#writePos) {
      throw new RangeError(`PacketBuffer position ${next} out of bounds [0, ${this.#writePos}]`);
    }
    this.#readPos = next;
  }

  /** Number of unread bytes remaining. */
  get remaining(): number {
    return this.#writePos - this.#readPos;
  }

  /** Advances the read cursor by {@code count} bytes without returning data. */
  skip(count: number): void {
    this.position = this.#readPos + count;
  }

  /** Returns an exact copy of the written bytes. */
  toUint8Array(): Uint8Array {
    return this.#buf.slice(0, this.#writePos);
  }

  /** Writes an unsigned 8-bit integer. */
  p1(value: number): this {
    this.#ensureCapacity(1);
    this.#buf[this.#writePos] = value & 0xff;
    this.#writePos += 1;
    return this;
  }

  /** Writes an 8-bit integer encoded for {@code g1_alt1} ({@code value + 128}). */
  p1Alt1(value: number): this {
    return this.p1((value + 128) & 0xff);
  }

  /** Writes an 8-bit integer encoded for {@code g1_alt2} ({@code -value}). */
  p1Alt2(value: number): this {
    return this.p1(-value & 0xff);
  }

  /** Writes an 8-bit integer encoded for {@code g1_alt3} ({@code 128 - value}). */
  p1Alt3(value: number): this {
    return this.p1((128 - value) & 0xff);
  }

  /** Writes a big-endian 16-bit integer. */
  p2(value: number): this {
    return this.p1(value >>> 8).p1(value);
  }

  /** Writes a little-endian 16-bit integer encoded for {@code g2_alt1}. */
  p2Alt1(value: number): this {
    return this.p1(value).p1(value >>> 8);
  }

  /** Writes a 16-bit integer encoded for {@code g2_alt2} (high byte, low byte + 128). */
  p2Alt2(value: number): this {
    return this.p1(value >>> 8).p1(value + 128);
  }

  /** Writes a 16-bit integer encoded for {@code g2_alt3} (low byte + 128, high byte). */
  p2Alt3(value: number): this {
    return this.p1(value + 128).p1(value >>> 8);
  }

  /** Writes a big-endian 24-bit integer. */
  p3(value: number): this {
    return this.p1(value >>> 16).p2(value);
  }

  /** Writes a big-endian 32-bit integer. */
  p4(value: number): this {
    return this.p2(value >>> 16).p2(value);
  }

  /** Writes a little-endian 32-bit integer encoded for {@code g4_alt1}. */
  p4Alt1(value: number): this {
    return this.p2Alt1(value).p2Alt1(value >>> 16);
  }

  /** Writes a middle-endian 32-bit integer encoded for {@code g4_alt2}. */
  p4Alt2(value: number): this {
    return this.p2(value).p2(value >>> 16);
  }

  /** Writes a middle-endian 32-bit integer encoded for {@code g4_alt3}. */
  p4Alt3(value: number): this {
    return this.p2Alt1(value >>> 16).p2Alt1(value);
  }

  /** Writes a big-endian unsigned 64-bit integer. */
  p8(value: bigint): this {
    return this.p4(Number((value >> 32n) & 0xffff_ffffn)).p4(Number(value & 0xffff_ffffn));
  }

  /** Writes a 1-or-2-byte smart integer matching {@code gSmart1Or2}. */
  pSmart1Or2(value: number): this {
    if (value < 0 || value > 32767) {
      throw new RangeError(`pSmart1Or2 value ${value} out of range [0, 32767]`);
    }
    return value < 128 ? this.p1(value) : this.p2(value + 32768);
  }

  /** Writes a NUL-terminated CP1252 string matching {@code gStringCP1252ToUTF8}. */
  pjstr(value: string): this {
    return this.pbytes(encodeCp1252(value)).p1(0);
  }

  /** Writes a version-prefixed ({@code 0x00}) NUL-terminated CP1252 string matching {@code gjstr2}. */
  pjstr2(value: string): this {
    return this.p1(0).pjstr(value);
  }

  /** Appends raw bytes to the buffer. */
  pbytes(raw: Uint8Array): this {
    this.#ensureCapacity(raw.length);
    this.#buf.set(raw, this.#writePos);
    this.#writePos += raw.length;
    return this;
  }

  /** Reads an unsigned 8-bit integer. */
  g1(): number {
    if (this.#readPos >= this.#writePos) {
      throw new RangeError("PacketBuffer underflow on g1");
    }
    const value = this.#buf[this.#readPos] ?? 0;
    this.#readPos += 1;
    return value;
  }

  /** Reads a signed 8-bit integer. */
  g1s(): number {
    const value = this.g1();
    return value > 127 ? value - 256 : value;
  }

  /** Reads an unsigned 8-bit integer decoded via {@code (byte - 128) & 0xFF}. */
  g1Alt1(): number {
    return (this.g1() - 128) & 0xff;
  }

  /** Reads an unsigned 8-bit integer decoded via {@code (-byte) & 0xFF}. */
  g1Alt2(): number {
    return -this.g1() & 0xff;
  }

  /** Reads an unsigned 8-bit integer decoded via {@code (128 - byte) & 0xFF}. */
  g1Alt3(): number {
    return (128 - this.g1()) & 0xff;
  }

  /** Reads a signed 8-bit integer decoded via {@code g1Alt3}. */
  g1sAlt3(): number {
    const value = this.g1Alt3();
    return value > 127 ? value - 256 : value;
  }

  /** Reads a big-endian unsigned 16-bit integer. */
  g2(): number {
    return (this.g1() << 8) | this.g1();
  }

  /** Reads a little-endian unsigned 16-bit integer matching {@code g2_alt1}. */
  g2Alt1(): number {
    const lo = this.g1();
    return (this.g1() << 8) | lo;
  }

  /** Reads a 16-bit integer decoded via {@code g2_alt2}. */
  g2Alt2(): number {
    const hi = this.g1();
    return (hi << 8) | ((this.g1() - 128) & 0xff);
  }

  /** Reads a 16-bit integer decoded via {@code g2_alt3}. */
  g2Alt3(): number {
    const lo = (this.g1() - 128) & 0xff;
    return (this.g1() << 8) | lo;
  }

  /** Reads a big-endian unsigned 24-bit integer. */
  g3(): number {
    return (this.g1() << 16) | (this.g1() << 8) | this.g1();
  }

  /** Reads a big-endian unsigned 32-bit integer. */
  g4(): number {
    return ((this.g1() << 24) | (this.g1() << 16) | (this.g1() << 8) | this.g1()) >>> 0;
  }

  /** Reads a big-endian signed 32-bit integer. */
  g4s(): number {
    const value = this.g4();
    return value >= 0x8000_0000 ? value - 0x1_0000_0000 : value;
  }

  /** Reads a big-endian unsigned 64-bit integer. */
  g8(): bigint {
    return (BigInt(this.g4()) << 32n) | BigInt(this.g4());
  }

  /** Reads a 1-or-2-byte smart integer matching {@code gSmart1Or2}. */
  gSmart1Or2(): number {
    if (this.#readPos >= this.#writePos) {
      throw new RangeError("PacketBuffer underflow on gSmart1Or2");
    }
    return (this.#buf[this.#readPos] ?? 0) < 128 ? this.g1() : this.g2() - 32768;
  }

  /** Reads a NUL-terminated CP1252 string. */
  gjstr(): string {
    const start = this.#readPos;
    while (this.#readPos < this.#writePos && (this.#buf[this.#readPos] ?? 0) !== 0) {
      this.#readPos += 1;
    }
    if (this.#readPos >= this.#writePos) {
      throw new RangeError("PacketBuffer unterminated gjstr");
    }
    const slice = this.#buf.subarray(start, this.#readPos);
    this.#readPos += 1;
    return decodeCp1252(slice);
  }

  /** Reads a version-prefixed ({@code 0x00}) NUL-terminated CP1252 string. */
  gjstr2(): string {
    const version = this.g1();
    if (version !== 0) {
      throw new Error(`Invalid gjstr2 version byte: ${version}`);
    }
    return this.gjstr();
  }

  /** Reads {@code count} raw bytes as a copy. */
  gbytes(count: number): Uint8Array {
    if (count < 0 || this.#readPos + count > this.#writePos) {
      throw new RangeError(`PacketBuffer underflow on gbytes(${count})`);
    }
    const slice = this.#buf.slice(this.#readPos, this.#readPos + count);
    this.#readPos += count;
    return slice;
  }

  #ensureCapacity(extra: number): void {
    const needed = this.#writePos + extra;
    if (needed <= this.#buf.length) {
      return;
    }
    let nextCapacity = Math.max(64, this.#buf.length * 2);
    while (nextCapacity < needed) {
      nextCapacity *= 2;
    }
    const grown = new Uint8Array(nextCapacity);
    grown.set(this.#buf.subarray(0, this.#writePos));
    this.#buf = grown;
  }
}
