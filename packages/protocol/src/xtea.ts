const XTEA_ROUNDS = 32;
const XTEA_DELTA = 0x9e37_79b9;

/** Four 32-bit XTEA key words for an encrypted revision-592 map square. */
export type XteaKey = readonly [number, number, number, number];

/** All-zero XTEA key indicating an unencrypted map square. */
export const ZERO_XTEA_KEY: XteaKey = [0, 0, 0, 0];

/** Returns true when all four XTEA key words are zero. */
export function isZeroXteaKey(key: XteaKey): boolean {
  return key[0] === 0 && key[1] === 0 && key[2] === 0 && key[3] === 0;
}

/** Decrypts raw 8-byte XTEA/ECB blocks matching the client's {@code Packet.tinyKeyEncrypt}. */
export function xteaDecryptRaw(data: Uint8Array, key: XteaKey): Uint8Array {
  const blocks = Math.trunc(data.length / 8);
  const out = new Uint8Array(data);
  if (blocks === 0) {
    return out;
  }
  const words: readonly [number, number, number, number] = [
    key[0] >>> 0,
    key[1] >>> 0,
    key[2] >>> 0,
    key[3] >>> 0,
  ];
  const view = new DataView(out.buffer, out.byteOffset, out.byteLength);

  for (let block = 0; block < blocks; block += 1) {
    const offset = block * 8;
    let v0 = view.getUint32(offset, false);
    let v1 = view.getUint32(offset + 4, false);
    let sum = Math.imul(XTEA_DELTA, XTEA_ROUNDS) >>> 0;

    for (let round = 0; round < XTEA_ROUNDS; round += 1) {
      const k1 = words[(sum >>> 11) & 3] ?? 0;
      const mix0 = (((v0 << 4) ^ (v0 >>> 5)) + v0) >>> 0;
      v1 = (v1 - ((mix0 ^ ((sum + k1) >>> 0)) >>> 0)) >>> 0;
      sum = (sum - XTEA_DELTA) >>> 0;
      const k0 = words[sum & 3] ?? 0;
      const mix1 = (((v1 << 4) ^ (v1 >>> 5)) + v1) >>> 0;
      v0 = (v0 - ((mix1 ^ ((sum + k0) >>> 0)) >>> 0)) >>> 0;
    }

    view.setUint32(offset, v0, false);
    view.setUint32(offset + 4, v1, false);
  }
  return out;
}

/** Encrypts raw 8-byte XTEA/ECB blocks matching the client's {@code Packet.tinyKeyEncrypt}. */
export function xteaEncryptRaw(data: Uint8Array, key: XteaKey): Uint8Array {
  const blocks = Math.trunc(data.length / 8);
  const out = new Uint8Array(data);
  if (blocks === 0) {
    return out;
  }
  const words: readonly [number, number, number, number] = [
    key[0] >>> 0,
    key[1] >>> 0,
    key[2] >>> 0,
    key[3] >>> 0,
  ];
  const view = new DataView(out.buffer, out.byteOffset, out.byteLength);

  for (let block = 0; block < blocks; block += 1) {
    const offset = block * 8;
    let v0 = view.getUint32(offset, false);
    let v1 = view.getUint32(offset + 4, false);
    let sum = 0;

    for (let round = 0; round < XTEA_ROUNDS; round += 1) {
      const k0 = words[sum & 3] ?? 0;
      const mix0 = (((v1 << 4) ^ (v1 >>> 5)) + v1) >>> 0;
      v0 = (v0 + ((mix0 ^ ((sum + k0) >>> 0)) >>> 0)) >>> 0;
      sum = (sum + XTEA_DELTA) >>> 0;
      const k1 = words[(sum >>> 11) & 3] ?? 0;
      const mix1 = (((v0 << 4) ^ (v0 >>> 5)) + v0) >>> 0;
      v1 = (v1 + ((mix1 ^ ((sum + k1) >>> 0)) >>> 0)) >>> 0;
    }

    view.setUint32(offset, v0, false);
    view.setUint32(offset + 4, v1, false);
  }
  return out;
}

/** Decrypts a JS5 container in XTEA/ECB mode starting past its 5-byte plaintext header. */
export function xteaDecryptContainer(data: Uint8Array, key: XteaKey, start = 5): Uint8Array {
  if (isZeroXteaKey(key) || data.length < start + 8) {
    return data;
  }

  const words: readonly [number, number, number, number] = [
    key[0] >>> 0,
    key[1] >>> 0,
    key[2] >>> 0,
    key[3] >>> 0,
  ];
  const out = new Uint8Array(data);
  const view = new DataView(out.buffer, out.byteOffset, out.byteLength);

  const compression = out[0] ?? 0;
  const compressedLen = view.getUint32(1, false);
  const region = compressedLen + (compression === 0 ? 0 : 4);
  const available = Math.max(0, out.length - start);
  const blocks = Math.trunc(Math.min(region, available) / 8);

  for (let block = 0; block < blocks; block += 1) {
    const offset = start + block * 8;
    let v0 = view.getUint32(offset, false);
    let v1 = view.getUint32(offset + 4, false);
    let sum = Math.imul(XTEA_DELTA, XTEA_ROUNDS) >>> 0;

    for (let round = 0; round < XTEA_ROUNDS; round += 1) {
      const k1 = words[(sum >>> 11) & 3] ?? 0;
      const mix0 = (((v0 << 4) ^ (v0 >>> 5)) + v0) >>> 0;
      v1 = (v1 - ((mix0 ^ ((sum + k1) >>> 0)) >>> 0)) >>> 0;
      sum = (sum - XTEA_DELTA) >>> 0;
      const k0 = words[sum & 3] ?? 0;
      const mix1 = (((v1 << 4) ^ (v1 >>> 5)) + v1) >>> 0;
      v0 = (v0 - ((mix1 ^ ((sum + k0) >>> 0)) >>> 0)) >>> 0;
    }

    view.setUint32(offset, v0, false);
    view.setUint32(offset + 4, v1, false);
  }

  return out;
}
