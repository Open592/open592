import { gunzipSync, gzipSync } from "node:zlib";

import { decompressJagexBzip2 } from "./bzip2.ts";

/** Container compression identifiers stored in the first byte of a JS5 container. */
export const COMPRESSION = {
  NONE: 0,
  BZIP2: 1,
  GZIP: 2,
  LZMA: 3,
} as const;

/** Decoded JS5 container envelope metadata and uncompressed payload bytes. */
export interface DecodedContainer {
  /** Container compression type (0 none, 1 bzip2, 2 gzip, 3 lzma). */
  readonly compression: number;
  /** Decompressed group payload bytes. */
  readonly payload: Uint8Array;
  /** Optional trailing 16-bit on-disk version trailer, if present. */
  readonly version: number | undefined;
}

/** Computes the signed 32-bit Java {@code String.hashCode()} used by JS5 reference tables. */
export function nameHash(name: string): number {
  let hash = 0;
  for (const ch of name) {
    const code = ch.codePointAt(0) ?? 0;
    hash = (Math.imul(hash, 31) + code) >>> 0;
  }
  return hash >= 0x8000_0000 ? hash - 0x1_0000_0000 : hash;
}

/** Strips any trailing 2-byte version trailer from a stored JS5 container for wire transmission. */
export function wireContainer(raw: Uint8Array): Uint8Array {
  if (raw.length < 5) {
    throw new Error(`JS5 container too short: ${raw.length} bytes`);
  }
  const view = new DataView(raw.buffer, raw.byteOffset, raw.byteLength);
  const compression = raw[0] ?? 0;
  const compressedLength = view.getUint32(1, false);
  const exactLength = 5 + compressedLength + (compression === 0 ? 0 : 4);
  if (exactLength > raw.length) {
    throw new Error(`JS5 container truncated: header requires ${exactLength}, got ${raw.length}`);
  }
  return raw.slice(0, exactLength);
}

/** Encodes a raw payload into a deterministic GZIP JS5 container with optional 2-byte version trailer. */
export function encodeGzipContainer(payload: Uint8Array, version?: number): Uint8Array {
  const compressed = gzipSync(payload, { level: 9 });
  const gzipBytes = new Uint8Array(compressed.buffer, compressed.byteOffset, compressed.byteLength);
  if (gzipBytes.length >= 10) {
    gzipBytes[4] = 0;
    gzipBytes[5] = 0;
    gzipBytes[6] = 0;
    gzipBytes[7] = 0;
    gzipBytes[9] = 0xff;
  }
  const trailerLen = version === undefined ? 0 : 2;
  const out = new Uint8Array(9 + gzipBytes.length + trailerLen);
  const view = new DataView(out.buffer);
  out[0] = COMPRESSION.GZIP;
  view.setUint32(1, gzipBytes.length, false);
  view.setUint32(5, payload.length, false);
  out.set(gzipBytes, 9);
  if (version !== undefined) {
    view.setUint16(9 + gzipBytes.length, version & 0xffff, false);
  }
  return out;
}

/** Decompresses a stored or wire JS5 container envelope into its raw payload bytes. */
export function decompressContainer(container: Uint8Array): DecodedContainer {
  if (container.length < 5) {
    throw new Error(`JS5 container too short: ${container.length} bytes`);
  }
  const view = new DataView(container.buffer, container.byteOffset, container.byteLength);
  const compression = container[0] ?? 0;
  const compressedLen = view.getUint32(1, false);
  let offset = 5;
  let payload: Uint8Array;

  if (compression === COMPRESSION.NONE) {
    if (offset + compressedLen > container.length) {
      throw new Error("Truncated uncompressed JS5 container");
    }
    payload = container.slice(offset, offset + compressedLen);
    offset += compressedLen;
  } else {
    if (offset + 4 > container.length) {
      throw new Error("Truncated compressed JS5 container header");
    }
    const uncompressedLen = view.getUint32(offset, false);
    offset += 4;
    if (offset + compressedLen > container.length) {
      throw new Error("Truncated compressed JS5 container body");
    }
    const body = container.subarray(offset, offset + compressedLen);
    offset += compressedLen;

    if (compression === COMPRESSION.BZIP2) {
      payload = decompressJagexBzip2(body, uncompressedLen);
    } else if (compression === COMPRESSION.GZIP) {
      const inflated = gunzipSync(body);
      payload = new Uint8Array(inflated.buffer, inflated.byteOffset, inflated.byteLength);
      if (payload.length !== uncompressedLen) {
        throw new Error(
          `Gzip length mismatch: header ${uncompressedLen}, decompressed ${payload.length}`,
        );
      }
    } else {
      throw new Error(`Unsupported JS5 compression type ${compression}`);
    }
  }

  let version: number | undefined;
  if (container.length - offset >= 2) {
    version = view.getUint16(offset, false);
  }
  return { compression, payload, version };
}

/** Splits a decompressed multi-file JS5 group payload into its ordered member file buffers. */
export function unpackGroupFiles(payload: Uint8Array, fileCount: number): Uint8Array[] {
  if (fileCount <= 0) {
    return [];
  }
  if (fileCount === 1) {
    return [payload];
  }

  const chunks = payload.at(-1) ?? 0;
  const tableLen = chunks * fileCount * 4;
  const tableStart = payload.length - 1 - tableLen;
  if (tableStart < 0) {
    throw new Error("JS5 group stripe table overruns payload");
  }

  const view = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  const stripes: number[][] = Array.from({ length: fileCount }, () => []);
  const totals = new Int32Array(fileCount);

  let pos = tableStart;
  for (let chunk = 0; chunk < chunks; chunk += 1) {
    let delta = 0;
    for (let file = 0; file < fileCount; file += 1) {
      delta += view.getInt32(pos, false);
      pos += 4;
      stripes[file]?.push(delta);
      totals[file] = (totals[file] ?? 0) + delta;
    }
  }

  const files: Uint8Array[] = [];
  const cursors = new Int32Array(fileCount);
  for (let file = 0; file < fileCount; file += 1) {
    files.push(new Uint8Array(totals[file] ?? 0));
  }

  pos = 0;
  for (let chunk = 0; chunk < chunks; chunk += 1) {
    for (let file = 0; file < fileCount; file += 1) {
      const stripeLen = stripes[file]?.[chunk] ?? 0;
      const target = files[file];
      const cursor = cursors[file] ?? 0;
      if (target !== undefined) {
        target.set(payload.subarray(pos, pos + stripeLen), cursor);
      }
      cursors[file] = cursor + stripeLen;
      pos += stripeLen;
    }
  }
  return files;
}
