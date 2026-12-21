import { LsbBitWriter, writeDynamicDeflateBlock } from "./deflateHuffman.ts";
import type { DeflateToken } from "./deflateHuffman.ts";

const WINDOW_SIZE = 32_768;
const HASH_BITS = 15;
const HASH_SIZE = 1 << HASH_BITS;
const HASH_MASK = HASH_SIZE - 1;
const MIN_MATCH = 3;
const MAX_MATCH = 258;
const MAX_CHAIN = 4096;
const BLOCK_TOKEN_LIMIT = 16_384;

const LEN_BASE: readonly number[] = [
  3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131,
  163, 195, 227, 258,
];

const LEN_EXTRA: readonly number[] = [
  0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
];

const DIST_BASE: readonly number[] = [
  1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049,
  3073, 4097, 6145, 8193, 12_289, 16_385, 24_577,
];

const DIST_EXTRA: readonly number[] = [
  0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13,
];

function hash3(data: Uint8Array, pos: number): number {
  const b0 = data[pos] ?? 0;
  const b1 = data[pos + 1] ?? 0;
  const b2 = data[pos + 2] ?? 0;
  return (((b0 << 10) ^ (b1 << 5) ^ b2) & HASH_MASK) >>> 0;
}

function makeMatchToken(length: number, distance: number): DeflateToken {
  let lenIdx = LEN_BASE.length - 1;
  while (lenIdx > 0 && length < (LEN_BASE[lenIdx] ?? 0)) {
    lenIdx -= 1;
  }
  let distIdx = DIST_BASE.length - 1;
  while (distIdx > 0 && distance < (DIST_BASE[distIdx] ?? 0)) {
    distIdx -= 1;
  }
  return {
    litLenSym: 257 + lenIdx,
    lenExtraVal: length - (LEN_BASE[lenIdx] ?? 0),
    lenExtraBits: LEN_EXTRA[lenIdx] ?? 0,
    distSym: distIdx,
    distExtraVal: distance - (DIST_BASE[distIdx] ?? 0),
    distExtraBits: DIST_EXTRA[distIdx] ?? 0,
  };
}

function makeLiteralToken(byte: number): DeflateToken {
  return {
    litLenSym: byte,
    lenExtraVal: 0,
    lenExtraBits: 0,
    distSym: -1,
    distExtraVal: 0,
    distExtraBits: 0,
  };
}

interface MatchResult {
  readonly length: number;
  readonly distance: number;
}

function findBestMatch(
  data: Uint8Array,
  pos: number,
  headPos: number,
  prev: Int32Array,
  minBetterLen: number,
): MatchResult {
  const maxLen = Math.min(MAX_MATCH, data.length - pos);
  let bestLen = minBetterLen;
  let bestDist = 0;
  let candidate = headPos;
  let steps = 0;

  while (candidate >= 0 && steps < MAX_CHAIN) {
    const dist = pos - candidate;
    if (dist > WINDOW_SIZE) {
      break;
    }
    if (
      data[candidate + bestLen] === data[pos + bestLen] &&
      data[candidate] === data[pos] &&
      data[candidate + 1] === data[pos + 1]
    ) {
      let matchLen = 2;
      while (matchLen < maxLen && data[candidate + matchLen] === data[pos + matchLen]) {
        matchLen += 1;
      }
      if (matchLen > bestLen) {
        bestLen = matchLen;
        bestDist = dist;
        if (bestLen >= maxLen) {
          break;
        }
      }
    }
    candidate = prev[candidate] ?? -1;
    steps += 1;
  }

  return { length: bestLen, distance: bestDist };
}

/** Compresses {@code data} into a high-ratio RFC-1951 raw DEFLATE stream via lazy LZ77 and optimal Huffman. */
export function deflateRawHighRatio(data: Uint8Array): Uint8Array {
  const head = new Int32Array(HASH_SIZE);
  head.fill(-1);
  const prev = new Int32Array(data.length);
  prev.fill(-1);

  const insertPos = (pos: number): number => {
    if (pos + 2 >= data.length) {
      return -1;
    }
    const h = hash3(data, pos);
    const oldHead = head[h] ?? -1;
    prev[pos] = oldHead;
    head[h] = pos;
    return oldHead;
  };

  const blocks: DeflateToken[][] = [];
  let currentBlock: DeflateToken[] = [];
  let pos = 0;
  let pendingMatch: MatchResult | undefined;

  const pushToken = (token: DeflateToken): void => {
    currentBlock.push(token);
    if (currentBlock.length >= BLOCK_TOKEN_LIMIT) {
      blocks.push(currentBlock);
      currentBlock = [];
    }
  };

  while (pos < data.length) {
    let current = pendingMatch;
    pendingMatch = undefined;

    if (current === undefined) {
      const oldHead = insertPos(pos);
      if (pos + MIN_MATCH <= data.length && oldHead >= 0) {
        const found = findBestMatch(data, pos, oldHead, prev, MIN_MATCH - 1);
        if (found.length >= MIN_MATCH) {
          current = found;
        }
      }
    }

    if (current === undefined) {
      pushToken(makeLiteralToken(data[pos] ?? 0));
      pos += 1;
      continue;
    }

    if (current.length < MAX_MATCH && pos + 1 + MIN_MATCH <= data.length) {
      const nextOldHead = insertPos(pos + 1);
      const lazy =
        nextOldHead >= 0
          ? findBestMatch(data, pos + 1, nextOldHead, prev, current.length)
          : { length: 0, distance: 0 };
      if (lazy.length > current.length) {
        pushToken(makeLiteralToken(data[pos] ?? 0));
        pendingMatch = lazy;
        pos += 1;
        continue;
      }
      pushToken(makeMatchToken(current.length, current.distance));
      for (let step = 2; step < current.length; step += 1) {
        insertPos(pos + step);
      }
      pos += current.length;
      continue;
    }

    pushToken(makeMatchToken(current.length, current.distance));
    for (let step = 1; step < current.length; step += 1) {
      insertPos(pos + step);
    }
    pos += current.length;
  }

  if (currentBlock.length > 0 || blocks.length === 0) {
    blocks.push(currentBlock);
  }

  const writer = new LsbBitWriter(Math.max(128, Math.trunc(data.length / 2)));
  for (let i = 0; i < blocks.length; i += 1) {
    const block = blocks[i];
    if (block !== undefined) {
      writeDynamicDeflateBlock(writer, i === blocks.length - 1, block);
    }
  }
  return writer.finish();
}
