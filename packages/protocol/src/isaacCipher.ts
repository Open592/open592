const STATE_SIZE = 256;
const GOLDEN_RATIO = 0x9e37_79b9;

/** Revision-592 ISAAC stream cipher matching the client's {@code IsaacRandom} opcode encipherment. */
export class IsaacCipher {
  readonly #randResult = new Uint32Array(STATE_SIZE);
  readonly #memory = new Uint32Array(STATE_SIZE);
  #aa = 0;
  #bb = 0;
  #cc = 0;
  #count = 0;

  /** Seeds a new ISAAC generator from the login session key words. */
  constructor(seed: readonly number[]) {
    const limit = Math.min(seed.length, STATE_SIZE);
    for (let i = 0; i < limit; i += 1) {
      this.#randResult[i] = (seed[i] ?? 0) >>> 0;
    }
    this.#initialize();
  }

  /** Returns the next unsigned 32-bit keystream word. */
  nextInt(): number {
    if (this.#count === 0) {
      this.#generate();
      this.#count = STATE_SIZE;
    }
    this.#count -= 1;
    return this.#randResult[this.#count] ?? 0;
  }

  /** Enciphers a server-to-client opcode into 1 byte (opcodes 0..127) or 2 bytes (128+). */
  encodeOpcode(opcode: number): Uint8Array {
    if (opcode < 128) {
      return new Uint8Array([(opcode + this.nextInt()) & 0xff]);
    }
    const first = ((opcode >>> 8) + 128 + this.nextInt()) & 0xff;
    const second = ((opcode & 0xff) + this.nextInt()) & 0xff;
    return new Uint8Array([first, second]);
  }

  /** Deciphers the first byte of an incoming client-to-server opcode. */
  decodeOpcodeByte(encodedByte: number): number {
    return (encodedByte - this.nextInt()) & 0xff;
  }

  #initialize(): void {
    let a0 = GOLDEN_RATIO;
    let a1 = GOLDEN_RATIO;
    let a2 = GOLDEN_RATIO;
    let a3 = GOLDEN_RATIO;
    let a4 = GOLDEN_RATIO;
    let a5 = GOLDEN_RATIO;
    let a6 = GOLDEN_RATIO;
    let a7 = GOLDEN_RATIO;

    const mix = (): void => {
      a0 = (a0 ^ (a1 << 11)) >>> 0;
      a3 = (a3 + a0) >>> 0;
      a1 = (a1 + a2) >>> 0;
      a1 = (a1 ^ (a2 >>> 2)) >>> 0;
      a4 = (a4 + a1) >>> 0;
      a2 = (a2 + a3) >>> 0;
      a2 = (a2 ^ (a3 << 8)) >>> 0;
      a5 = (a5 + a2) >>> 0;
      a3 = (a3 + a4) >>> 0;
      a3 = (a3 ^ (a4 >>> 16)) >>> 0;
      a6 = (a6 + a3) >>> 0;
      a4 = (a4 + a5) >>> 0;
      a4 = (a4 ^ (a5 << 10)) >>> 0;
      a7 = (a7 + a4) >>> 0;
      a5 = (a5 + a6) >>> 0;
      a5 = (a5 ^ (a6 >>> 4)) >>> 0;
      a0 = (a0 + a5) >>> 0;
      a6 = (a6 + a7) >>> 0;
      a6 = (a6 ^ (a7 << 8)) >>> 0;
      a1 = (a1 + a6) >>> 0;
      a7 = (a7 + a0) >>> 0;
      a7 = (a7 ^ (a0 >>> 9)) >>> 0;
      a2 = (a2 + a7) >>> 0;
      a0 = (a0 + a1) >>> 0;
    };

    for (let round = 0; round < 4; round += 1) {
      mix();
    }

    const sources = [this.#randResult, this.#memory];
    for (const source of sources) {
      for (let i = 0; i < STATE_SIZE; i += 8) {
        a0 = (a0 + (source[i] ?? 0)) >>> 0;
        a1 = (a1 + (source[i + 1] ?? 0)) >>> 0;
        a2 = (a2 + (source[i + 2] ?? 0)) >>> 0;
        a3 = (a3 + (source[i + 3] ?? 0)) >>> 0;
        a4 = (a4 + (source[i + 4] ?? 0)) >>> 0;
        a5 = (a5 + (source[i + 5] ?? 0)) >>> 0;
        a6 = (a6 + (source[i + 6] ?? 0)) >>> 0;
        a7 = (a7 + (source[i + 7] ?? 0)) >>> 0;
        mix();
        this.#memory[i] = a0;
        this.#memory[i + 1] = a1;
        this.#memory[i + 2] = a2;
        this.#memory[i + 3] = a3;
        this.#memory[i + 4] = a4;
        this.#memory[i + 5] = a5;
        this.#memory[i + 6] = a6;
        this.#memory[i + 7] = a7;
      }
    }

    this.#generate();
    this.#count = STATE_SIZE;
  }

  #generate(): void {
    this.#cc = (this.#cc + 1) >>> 0;
    this.#bb = (this.#bb + this.#cc) >>> 0;

    for (let i = 0; i < STATE_SIZE; i += 1) {
      const x = this.#memory[i] ?? 0;
      const shiftKind = i & 3;
      if (shiftKind === 0) {
        this.#aa = (this.#aa ^ (this.#aa << 13)) >>> 0;
      } else if (shiftKind === 1) {
        this.#aa = (this.#aa ^ (this.#aa >>> 6)) >>> 0;
      } else if (shiftKind === 2) {
        this.#aa = (this.#aa ^ (this.#aa << 2)) >>> 0;
      } else {
        this.#aa = (this.#aa ^ (this.#aa >>> 16)) >>> 0;
      }
      this.#aa = (this.#aa + (this.#memory[(i + 128) & 0xff] ?? 0)) >>> 0;
      const y = (this.#bb + this.#aa + (this.#memory[(x >>> 2) & 0xff] ?? 0)) >>> 0;
      this.#memory[i] = y;
      this.#bb = (x + (this.#memory[(y >>> 10) & 0xff] ?? 0)) >>> 0;
      this.#randResult[i] = this.#bb;
    }
  }
}
