import {
  BzBitReader,
  decodeBzSymbol,
  readBzHuffmanTables,
  readBzSelectors,
} from "./bzip2Huffman.ts";

const GROUP_SIZE = 50;
const BLOCK_MAGIC_HI = 0x314159;
const BLOCK_MAGIC_LO = 0x265359;
const EOS_MAGIC_HI = 0x177245;
const EOS_MAGIC_LO = 0x385090;

function readSymbolMap(reader: BzBitReader): {
  readonly seqToUnseq: Uint8Array;
  readonly nInUse: number;
} {
  const inUse16 = reader.readBits(16);
  const seqToUnseq = new Uint8Array(256);
  let nInUse = 0;
  for (let i = 0; i < 16; i += 1) {
    if (((inUse16 >>> (15 - i)) & 1) === 0) {
      continue;
    }
    const subMask = reader.readBits(16);
    for (let j = 0; j < 16; j += 1) {
      if (((subMask >>> (15 - j)) & 1) === 1) {
        seqToUnseq[nInUse] = i * 16 + j;
        nInUse += 1;
      }
    }
  }
  return { seqToUnseq, nInUse };
}

function expandBwtAndRle1(
  tt: Uint32Array,
  unzftab: Int32Array,
  nBlock: number,
  origPtr: number,
  output: number[],
): void {
  if (origPtr < 0 || origPtr >= nBlock) {
    throw new Error(`Invalid BZip2 origPtr ${origPtr} for block length ${nBlock}`);
  }

  const cftab = new Int32Array(257);
  for (let i = 1; i <= 256; i += 1) {
    cftab[i] = (cftab[i - 1] ?? 0) + (unzftab[i - 1] ?? 0);
  }
  for (let i = 0; i < nBlock; i += 1) {
    const ch = (tt[i] ?? 0) & 0xff;
    const target = cftab[ch] ?? 0;
    tt[target] = (tt[target] ?? 0) | (i << 8);
    cftab[ch] = target + 1;
  }

  let tPos = (tt[origPtr] ?? 0) >>> 8;
  let remaining = nBlock;
  let prevByte = -1;
  let runCount = 0;

  while (remaining > 0) {
    const entry = tt[tPos] ?? 0;
    const ch = entry & 0xff;
    tPos = entry >>> 8;
    remaining -= 1;

    if (runCount === 4) {
      for (let repeat = 0; repeat < ch; repeat += 1) {
        output.push(prevByte);
      }
      runCount = 0;
      prevByte = -1;
    } else {
      output.push(ch);
      if (ch === prevByte) {
        runCount += 1;
      } else {
        prevByte = ch;
        runCount = 1;
      }
    }
  }
}

function decodeBlock(reader: BzBitReader, blockMaxSize: number, output: number[]): void {
  reader.readBits(16);
  reader.readBits(16);
  if (reader.readBits(1) === 1) {
    throw new Error("Randomized BZip2 blocks are unsupported");
  }
  const origPtr = reader.readBits(24);
  const { seqToUnseq, nInUse } = readSymbolMap(reader);

  const eob = nInUse + 1;
  const alphaSize = nInUse + 2;
  const groupCount = reader.readBits(3);
  const selectorCount = reader.readBits(15);
  const selectors = readBzSelectors(reader, groupCount, selectorCount);
  const tables = readBzHuffmanTables(reader, groupCount, alphaSize);

  const mtf = new Uint8Array(256);
  for (let i = 0; i < nInUse; i += 1) {
    mtf[i] = i;
  }

  const unzftab = new Int32Array(256);
  const tt = new Uint32Array(blockMaxSize);
  let nBlock = 0;
  let groupNo = -1;
  let groupPos = 0;
  let currentTable = tables[0];

  const nextSymbol = (): number => {
    if (groupPos === 0) {
      groupNo += 1;
      groupPos = GROUP_SIZE;
      const selector = selectors[groupNo] ?? 0;
      currentTable = tables[selector];
    }
    groupPos -= 1;
    if (currentTable === undefined) {
      throw new Error("Missing BZip2 Huffman table");
    }
    return decodeBzSymbol(reader, currentTable);
  };

  let sym = nextSymbol();
  while (sym !== eob) {
    if (sym === 0 || sym === 1) {
      let runLen = 0;
      let weight = 1;
      while (sym === 0 || sym === 1) {
        runLen += sym === 0 ? weight : weight * 2;
        weight <<= 1;
        sym = nextSymbol();
      }
      const uc = seqToUnseq[mtf[0] ?? 0] ?? 0;
      unzftab[uc] = (unzftab[uc] ?? 0) + runLen;
      for (let i = 0; i < runLen; i += 1) {
        tt[nBlock] = uc;
        nBlock += 1;
      }
    } else {
      const mtfIndex = sym - 1;
      const chosen = mtf[mtfIndex] ?? 0;
      for (let j = mtfIndex; j > 0; j -= 1) {
        mtf[j] = mtf[j - 1] ?? 0;
      }
      mtf[0] = chosen;
      const uc = seqToUnseq[chosen] ?? 0;
      unzftab[uc] = (unzftab[uc] ?? 0) + 1;
      tt[nBlock] = uc;
      nBlock += 1;
      sym = nextSymbol();
    }
  }

  expandBwtAndRle1(tt, unzftab, nBlock, origPtr, output);
}

/** Decompresses a standard BZip2 stream (including the 4-byte {@code BZh<1-9>} header). */
export function decompressBzip2(input: Uint8Array, expectedLength?: number): Uint8Array {
  if (input.length < 10) {
    throw new Error("BZip2 stream too short");
  }
  if (input[0] !== 0x42 || input[1] !== 0x5a || input[2] !== 0x68) {
    throw new Error("Invalid BZip2 stream header");
  }
  const level = (input[3] ?? 0) - 0x30;
  if (level < 1 || level > 9) {
    throw new Error(`Invalid BZip2 block size level: ${level}`);
  }

  const blockMaxSize = level * 100_000;
  const reader = new BzBitReader(input.subarray(4));
  const output: number[] = [];

  for (;;) {
    const hi = reader.readBits(24);
    const lo = reader.readBits(24);
    if (hi === EOS_MAGIC_HI && lo === EOS_MAGIC_LO) {
      break;
    }
    if (hi !== BLOCK_MAGIC_HI || lo !== BLOCK_MAGIC_LO) {
      throw new Error("Invalid BZip2 block magic");
    }
    decodeBlock(reader, blockMaxSize, output);
  }

  if (expectedLength !== undefined && output.length !== expectedLength) {
    throw new Error(`BZip2 length mismatch: expected ${expectedLength}, got ${output.length}`);
  }
  return Uint8Array.from(output);
}

/** Decompresses a Jagex headerless {@code BZh1} BZip2 payload from a JS5 container. */
export function decompressJagexBzip2(body: Uint8Array, expectedLength: number): Uint8Array {
  const withHeader = new Uint8Array(4 + body.length);
  withHeader[0] = 0x42;
  withHeader[1] = 0x5a;
  withHeader[2] = 0x68;
  withHeader[3] = 0x31;
  withHeader.set(body, 4);
  return decompressBzip2(withHeader, expectedLength);
}
