const MAX_ALPHA_SIZE = 258;
const MAX_CODE_LEN = 20;
const MAX_GROUPS = 6;

/** Bitstream reader for MSB-first BZip2 streams. */
export class BzBitReader {
  readonly #data: Uint8Array;
  #bytePos = 0;
  #bitBuf = 0;
  #bitCount = 0;

  /** Constructs a BZip2 bitstream reader over {@code data}. */
  constructor(data: Uint8Array) {
    this.#data = data;
  }

  /** Reads {@code count} bits MSB-first as an unsigned integer. */
  readBits(count: number): number {
    while (this.#bitCount < count) {
      if (this.#bytePos >= this.#data.length) {
        throw new RangeError("Unexpected end of BZip2 bitstream");
      }
      const nextByte = this.#data[this.#bytePos] ?? 0;
      this.#bytePos += 1;
      this.#bitBuf = (this.#bitBuf << 8) | nextByte;
      this.#bitCount += 8;
    }
    this.#bitCount -= count;
    return (this.#bitBuf >>> this.#bitCount) & ((1 << count) - 1);
  }
}

/** Canonical BZip2 Huffman decode table for one coding group. */
export interface BzHuffmanTable {
  /** Maximum valid code value per bit length. */
  readonly limit: Int32Array;
  /** Offset subtracted from the code per bit length. */
  readonly base: Int32Array;
  /** Symbol permutation ordered by code length then symbol index. */
  readonly perm: Int32Array;
  /** Minimum code bit length present in this table. */
  readonly minLen: number;
}

/** Builds a canonical BZip2 Huffman table from per-symbol bit lengths. */
export function buildBzHuffmanTable(lengths: Int32Array, alphaSize: number): BzHuffmanTable {
  let minLen = MAX_CODE_LEN;
  let maxLen = 0;
  for (let i = 0; i < alphaSize; i += 1) {
    const len = lengths[i] ?? 0;
    if (len < minLen) {
      minLen = len;
    }
    if (len > maxLen) {
      maxLen = len;
    }
  }

  const perm = new Int32Array(MAX_ALPHA_SIZE);
  let pp = 0;
  for (let len = minLen; len <= maxLen; len += 1) {
    for (let sym = 0; sym < alphaSize; sym += 1) {
      if (lengths[sym] === len) {
        perm[pp] = sym;
        pp += 1;
      }
    }
  }

  const base = new Int32Array(MAX_CODE_LEN + 2);
  const limit = new Int32Array(MAX_CODE_LEN + 2);
  for (let i = 0; i < alphaSize; i += 1) {
    const len = lengths[i] ?? 0;
    base[len + 1] = (base[len + 1] ?? 0) + 1;
  }
  for (let i = 1; i < base.length; i += 1) {
    base[i] = (base[i] ?? 0) + (base[i - 1] ?? 0);
  }

  let vec = 0;
  for (let len = minLen; len <= maxLen; len += 1) {
    vec += (base[len + 1] ?? 0) - (base[len] ?? 0);
    limit[len] = vec - 1;
    vec <<= 1;
  }
  for (let len = minLen + 1; len <= maxLen; len += 1) {
    base[len] = (((limit[len - 1] ?? 0) + 1) << 1) - (base[len] ?? 0);
  }

  return { limit, base, perm, minLen };
}

/** Decodes one symbol from {@code reader} using {@code table}. */
export function decodeBzSymbol(reader: BzBitReader, table: BzHuffmanTable): number {
  let len = table.minLen;
  let code = reader.readBits(len);
  while (code > (table.limit[len] ?? 0)) {
    len += 1;
    if (len > MAX_CODE_LEN) {
      throw new Error("Invalid BZip2 Huffman code length");
    }
    code = (code << 1) | reader.readBits(1);
  }
  return table.perm[code - (table.base[len] ?? 0)] ?? 0;
}

/** Reads and MTF-decodes BZip2 Huffman group selectors. */
export function readBzSelectors(
  reader: BzBitReader,
  groupCount: number,
  selectorCount: number,
): Uint8Array {
  const mtf = new Uint8Array(MAX_GROUPS);
  for (let i = 0; i < groupCount; i += 1) {
    mtf[i] = i;
  }
  const raw = new Uint8Array(selectorCount);
  for (let i = 0; i < selectorCount; i += 1) {
    let index = 0;
    while (reader.readBits(1) === 1) {
      index += 1;
      if (index >= groupCount) {
        throw new Error("BZip2 selector index out of range");
      }
    }
    raw[i] = index;
  }
  const selectors = new Uint8Array(selectorCount);
  for (let i = 0; i < selectorCount; i += 1) {
    const pos = raw[i] ?? 0;
    const chosen = mtf[pos] ?? 0;
    for (let j = pos; j > 0; j -= 1) {
      mtf[j] = mtf[j - 1] ?? 0;
    }
    mtf[0] = chosen;
    selectors[i] = chosen;
  }
  return selectors;
}

/** Reads delta-encoded Huffman bit lengths for all coding groups in a BZip2 block. */
export function readBzHuffmanTables(
  reader: BzBitReader,
  groupCount: number,
  alphaSize: number,
): BzHuffmanTable[] {
  const tables: BzHuffmanTable[] = [];
  for (let group = 0; group < groupCount; group += 1) {
    const lengths = new Int32Array(alphaSize);
    let curr = reader.readBits(5);
    for (let sym = 0; sym < alphaSize; sym += 1) {
      while (reader.readBits(1) === 1) {
        curr += reader.readBits(1) === 0 ? 1 : -1;
      }
      lengths[sym] = curr;
    }
    tables.push(buildBzHuffmanTable(lengths, alphaSize));
  }
  return tables;
}
