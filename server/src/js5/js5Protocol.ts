/** JS5 handshake status codes returned to the revision-592 client. */
export const JS5_STATUS = {
  OK: 0,
  OUT_OF_DATE: 6,
  SERVER_FULL: 7,
  IP_LIMITED: 9,
} as const;

/** JS5 4-byte request opcodes sent by {@code Js5NetQueue}. */
export const JS5_OPCODES = {
  PREFETCH: 0,
  URGENT: 1,
  LOGGED_IN: 2,
  LOGGED_OUT: 3,
  XOR_KEY: 4,
  CONNECTION_START: 6,
  DROP_REQUESTS: 7,
} as const;

/** Fixed wire block size for JS5 group response framing. */
export const JS5_BLOCK_SIZE = 512;

/** Parsed 4-byte JS5 client request frame. */
export interface Js5Request {
  /** Request opcode (0, 1, 2, 3, 4, 6, or 7). */
  readonly opcode: number;
  /** Archive identifier (opcodes 0/1) or XOR key byte (opcode 4). */
  readonly archive: number;
  /** Group identifier (opcodes 0/1). */
  readonly group: number;
  /** Raw 24-bit payload field for state messages (opcodes 2/3/6/7). */
  readonly payload: number;
}

/** Parses a 4-byte JS5 client message into its opcode and fields. */
export function parseJs5Request(frame: Uint8Array): Js5Request {
  if (frame.length < 4) {
    throw new RangeError(`JS5 request frame requires 4 bytes, got ${frame.length}`);
  }
  const opcode = frame[0] ?? 0;
  const archive = frame[1] ?? 0;
  const groupHi = frame[2] ?? 0;
  const groupLo = frame[3] ?? 0;
  const group = (groupHi << 8) | groupLo;
  const payload = (archive << 16) | group;
  return { opcode, archive, group, payload };
}

/** Frames a wire JS5 container into 512-byte blocks separated by {@code 0xFF} markers. */
export function frameJs5GroupResponse(
  archive: number,
  group: number,
  wireContainerBytes: Uint8Array,
  prefetch: boolean,
): Uint8Array {
  if (wireContainerBytes.length < 5) {
    throw new RangeError("JS5 wire container must be at least 5 bytes");
  }
  const compression = wireContainerBytes[0] ?? 0;
  const flags = compression | (prefetch ? 0x80 : 0);
  const body = wireContainerBytes.subarray(1);
  const firstChunkLen = Math.min(body.length, JS5_BLOCK_SIZE - 4);
  const remainingAfterFirst = body.length - firstChunkLen;
  const continuationBlocks =
    remainingAfterFirst === 0 ? 0 : Math.ceil(remainingAfterFirst / (JS5_BLOCK_SIZE - 1));
  const totalBytes = 4 + body.length + continuationBlocks;

  const out = new Uint8Array(totalBytes);
  out[0] = archive & 0xff;
  out[1] = (group >>> 8) & 0xff;
  out[2] = group & 0xff;
  out[3] = flags;
  out.set(body.subarray(0, firstChunkLen), 4);

  let bodyOffset = firstChunkLen;
  let outOffset = 4 + firstChunkLen;
  while (bodyOffset < body.length) {
    out[outOffset] = 0xff;
    outOffset += 1;
    const chunkLen = Math.min(body.length - bodyOffset, JS5_BLOCK_SIZE - 1);
    out.set(body.subarray(bodyOffset, bodyOffset + chunkLen), outOffset);
    bodyOffset += chunkLen;
    outOffset += chunkLen;
  }

  return out;
}

/** Applies the JS5 session XOR obfuscation byte to outbound bytes when non-zero. */
export function applyJs5Xor(data: Uint8Array, xorKey: number): Uint8Array {
  const key = xorKey & 0xff;
  if (key === 0) {
    return data;
  }
  const out = new Uint8Array(data.length);
  for (let i = 0; i < data.length; i += 1) {
    out[i] = (data[i] ?? 0) ^ key;
  }
  return out;
}
