const CL_ORDER: readonly number[] = [
  16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
];

/** Single LZ77 token emitted to a DEFLATE block encoder (literal byte or length/distance match). */
export interface DeflateToken {
  /** Lit/len symbol (0..255 literal, 257..285 match length code). */
  readonly litLenSym: number;
  /** Extra length bits value (0 for literals). */
  readonly lenExtraVal: number;
  /** Number of extra length bits (0..5). */
  readonly lenExtraBits: number;
  /** Distance code (0..29) for match tokens, or -1 for literals. */
  readonly distSym: number;
  /** Extra distance bits value. */
  readonly distExtraVal: number;
  /** Number of extra distance bits (0..13). */
  readonly distExtraBits: number;
}

/** LSB-first bit writer conforming to RFC-1951 DEFLATE stream layout. */
export class LsbBitWriter {
  #buf: Uint8Array;
  #bytePos = 0;
  #bitBuf = 0;
  #bitCount = 0;

  /** Allocates an LSB-first bit writer with an initial byte capacity. */
  constructor(initialCapacity = 4096) {
    this.#buf = new Uint8Array(Math.max(64, initialCapacity));
  }

  /** Writes the lowest {@code count} bits of {@code value} LSB-first. */
  writeBits(value: number, count: number): void {
    this.#bitBuf |= (value & ((1 << count) - 1)) << this.#bitCount;
    this.#bitCount += count;
    while (this.#bitCount >= 8) {
      this.#pushByte(this.#bitBuf & 0xff);
      this.#bitBuf >>>= 8;
      this.#bitCount -= 8;
    }
  }

  /** Flushes any trailing partial byte padded with zero bits and returns exact output bytes. */
  finish(): Uint8Array {
    if (this.#bitCount > 0) {
      this.#pushByte(this.#bitBuf & 0xff);
      this.#bitBuf = 0;
      this.#bitCount = 0;
    }
    return this.#buf.slice(0, this.#bytePos);
  }

  #pushByte(byte: number): void {
    if (this.#bytePos >= this.#buf.length) {
      const grown = new Uint8Array(this.#buf.length * 2);
      grown.set(this.#buf);
      this.#buf = grown;
    }
    this.#buf[this.#bytePos] = byte;
    this.#bytePos += 1;
  }
}

interface PackageItem {
  readonly weight: number;
  readonly symbols: readonly number[];
}

/** Computes optimal length-limited canonical Huffman bit lengths via Package-Merge. */
export function buildLengthLimitedLengths(freqs: Uint32Array, maxBits: number): Uint8Array {
  const lengths = new Uint8Array(freqs.length);
  const active: PackageItem[] = [];
  for (let sym = 0; sym < freqs.length; sym += 1) {
    const weight = freqs[sym] ?? 0;
    if (weight > 0) {
      active.push({ weight, symbols: [sym] });
    }
  }
  if (active.length === 0) {
    return lengths;
  }
  if (active.length === 1) {
    const only = active[0]?.symbols[0];
    if (only !== undefined) {
      lengths[only] = 1;
    }
    return lengths;
  }

  active.sort((a, b) => a.weight - b.weight);
  let prevLevel: PackageItem[] = [];

  for (let level = 0; level < maxBits; level += 1) {
    const combined: PackageItem[] = [...active];
    const pairCount = Math.trunc(prevLevel.length / 2);
    for (let i = 0; i < pairCount; i += 1) {
      const left = prevLevel[i * 2];
      const right = prevLevel[i * 2 + 1];
      if (left !== undefined && right !== undefined) {
        combined.push({
          weight: left.weight + right.weight,
          symbols: [...left.symbols, ...right.symbols],
        });
      }
    }
    combined.sort((a, b) => a.weight - b.weight);
    prevLevel = combined;
  }

  const take = 2 * active.length - 2;
  for (let i = 0; i < take; i += 1) {
    const item = prevLevel[i];
    if (item === undefined) {
      continue;
    }
    for (const sym of item.symbols) {
      lengths[sym] = (lengths[sym] ?? 0) + 1;
    }
  }
  return lengths;
}

function reverseBits(code: number, length: number): number {
  let reversed = 0;
  let remaining = code;
  for (let i = 0; i < length; i += 1) {
    reversed = (reversed << 1) | (remaining & 1);
    remaining >>>= 1;
  }
  return reversed;
}

/** Builds bit-reversed RFC-1951 canonical Huffman codes ready for LSB-first emission. */
export function buildCanonicalCodes(lengths: Uint8Array, maxBits: number): Uint16Array {
  const blCount = new Uint16Array(maxBits + 1);
  for (const len of lengths) {
    if (len > 0) {
      blCount[len] = (blCount[len] ?? 0) + 1;
    }
  }

  const nextCode = new Uint16Array(maxBits + 1);
  let code = 0;
  for (let bits = 1; bits <= maxBits; bits += 1) {
    code = (code + (blCount[bits - 1] ?? 0)) << 1;
    nextCode[bits] = code;
  }

  const codes = new Uint16Array(lengths.length);
  for (let sym = 0; sym < lengths.length; sym += 1) {
    const len = lengths[sym] ?? 0;
    if (len > 0) {
      const assigned = nextCode[len] ?? 0;
      nextCode[len] = assigned + 1;
      codes[sym] = reverseBits(assigned, len);
    }
  }
  return codes;
}

interface RleEntry {
  readonly sym: number;
  readonly extraBits: number;
  readonly extraVal: number;
}

function rleEncodeCodeLengths(combined: Uint8Array): RleEntry[] {
  const entries: RleEntry[] = [];
  let i = 0;
  while (i < combined.length) {
    const current = combined[i] ?? 0;
    let run = 1;
    while (i + run < combined.length && combined[i + run] === current) {
      run += 1;
    }
    const nextI = i + run;
    if (current === 0) {
      while (run >= 11) {
        const take = Math.min(run, 138);
        entries.push({ sym: 18, extraBits: 7, extraVal: take - 11 });
        run -= take;
      }
      if (run >= 3) {
        entries.push({ sym: 17, extraBits: 3, extraVal: run - 3 });
        run = 0;
      }
      while (run > 0) {
        entries.push({ sym: 0, extraBits: 0, extraVal: 0 });
        run -= 1;
      }
    } else {
      entries.push({ sym: current, extraBits: 0, extraVal: 0 });
      run -= 1;
      while (run >= 3) {
        const take = Math.min(run, 6);
        entries.push({ sym: 16, extraBits: 2, extraVal: take - 3 });
        run -= take;
      }
      while (run > 0) {
        entries.push({ sym: current, extraBits: 0, extraVal: 0 });
        run -= 1;
      }
    }
    i = nextI;
  }
  return entries;
}

/** Writes one RFC-1951 dynamic-Huffman block (BTYPE 2) for {@code tokens}. */
export function writeDynamicDeflateBlock(
  writer: LsbBitWriter,
  isFinal: boolean,
  tokens: readonly DeflateToken[],
): void {
  const litLenFreq = new Uint32Array(286);
  const distFreq = new Uint32Array(30);
  litLenFreq[256] = 1;

  for (const token of tokens) {
    litLenFreq[token.litLenSym] = (litLenFreq[token.litLenSym] ?? 0) + 1;
    if (token.distSym >= 0) {
      distFreq[token.distSym] = (distFreq[token.distSym] ?? 0) + 1;
    }
  }
  if (!distFreq.some((count) => count > 0)) {
    distFreq[0] = 1;
  }

  const litLenLengths = buildLengthLimitedLengths(litLenFreq, 15);
  const distLengths = buildLengthLimitedLengths(distFreq, 15);
  const litLenCodes = buildCanonicalCodes(litLenLengths, 15);
  const distCodes = buildCanonicalCodes(distLengths, 15);

  let hlit = 286;
  while (hlit > 257 && (litLenLengths[hlit - 1] ?? 0) === 0) {
    hlit -= 1;
  }
  let hdist = 30;
  while (hdist > 1 && (distLengths[hdist - 1] ?? 0) === 0) {
    hdist -= 1;
  }

  const combined = new Uint8Array(hlit + hdist);
  combined.set(litLenLengths.subarray(0, hlit), 0);
  combined.set(distLengths.subarray(0, hdist), hlit);
  const rle = rleEncodeCodeLengths(combined);

  const clFreq = new Uint32Array(19);
  for (const entry of rle) {
    clFreq[entry.sym] = (clFreq[entry.sym] ?? 0) + 1;
  }
  const clLengths = buildLengthLimitedLengths(clFreq, 7);
  const clCodes = buildCanonicalCodes(clLengths, 7);

  let hclen = 19;
  while (hclen > 4 && (clLengths[CL_ORDER[hclen - 1] ?? 0] ?? 0) === 0) {
    hclen -= 1;
  }

  writer.writeBits(isFinal ? 1 : 0, 1);
  writer.writeBits(2, 2);
  writer.writeBits(hlit - 257, 5);
  writer.writeBits(hdist - 1, 5);
  writer.writeBits(hclen - 4, 4);

  for (let i = 0; i < hclen; i += 1) {
    writer.writeBits(clLengths[CL_ORDER[i] ?? 0] ?? 0, 3);
  }
  for (const entry of rle) {
    writer.writeBits(clCodes[entry.sym] ?? 0, clLengths[entry.sym] ?? 0);
    if (entry.extraBits > 0) {
      writer.writeBits(entry.extraVal, entry.extraBits);
    }
  }

  for (const token of tokens) {
    writer.writeBits(litLenCodes[token.litLenSym] ?? 0, litLenLengths[token.litLenSym] ?? 0);
    if (token.lenExtraBits > 0) {
      writer.writeBits(token.lenExtraVal, token.lenExtraBits);
    }
    if (token.distSym >= 0) {
      writer.writeBits(distCodes[token.distSym] ?? 0, distLengths[token.distSym] ?? 0);
      if (token.distExtraBits > 0) {
        writer.writeBits(token.distExtraVal, token.distExtraBits);
      }
    }
  }
  writer.writeBits(litLenCodes[256] ?? 0, litLenLengths[256] ?? 0);
}
