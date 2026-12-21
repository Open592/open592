/** RSA key parameters used for the revision-592 login block exchange. */
export interface RsaKeyPair {
  /** Shared RSA modulus {@code n}. */
  readonly modulus: bigint;
  /** Public exponent {@code e} matching the client's {@code RSA.EXPONENT}. */
  readonly publicExponent: bigint;
  /** Private exponent {@code d} used by the server to decrypt login blocks. */
  readonly privateExponent: bigint;
}

/** Development RSA-512 keypair matching the 592 client validation overlay. */
export const DEV_RSA_KEYPAIR: RsaKeyPair = {
  modulus:
    8003762469704395919899150656418912080253822184898512926330998721051498434102699293640276422323422820193366841438285072378756229707037687787424195814514477n,
  publicExponent: 65537n,
  privateExponent:
    6252233389329944140245006909919071729688487827576473889001868860708171907989051588349610227605783037563848025726878525188669898992858197928694295865806933n,
};

function bytesToBigInt(bytes: Uint8Array): bigint {
  let value = 0n;
  for (const byte of bytes) {
    value = (value << 8n) | BigInt(byte);
  }
  return value;
}

function bigIntToBytes(value: bigint): Uint8Array {
  if (value < 0n) {
    throw new RangeError("RSA value cannot be negative");
  }
  if (value === 0n) {
    return new Uint8Array([0]);
  }
  let hex = value.toString(16);
  if (hex.length % 2 !== 0) {
    hex = `0${hex}`;
  }
  const out = new Uint8Array(hex.length / 2);
  for (let i = 0; i < out.length; i += 1) {
    out[i] = Number.parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  }
  return out;
}

function modPow(base: bigint, exponent: bigint, modulus: bigint): bigint {
  if (modulus <= 1n) {
    return 0n;
  }
  let result = 1n;
  let curBase = ((base % modulus) + modulus) % modulus;
  let curExp = exponent;
  while (curExp > 0n) {
    if ((curExp & 1n) === 1n) {
      result = (result * curBase) % modulus;
    }
    curBase = (curBase * curBase) % modulus;
    curExp >>= 1n;
  }
  return result;
}

/** Encrypts a plaintext login block using raw textbook RSA matching {@code Packet.rsaEncrypt}. */
export function rsaEncrypt(
  plaintext: Uint8Array,
  publicExponent: bigint,
  modulus: bigint,
): Uint8Array {
  const numeric = bytesToBigInt(plaintext);
  const encrypted = modPow(numeric, publicExponent, modulus);
  return bigIntToBytes(encrypted);
}

/** Decrypts revision-592 RSA login blocks using configurable modulus and private exponent. */
export class RsaDecryptor {
  readonly #privateExponent: bigint;
  readonly #modulus: bigint;

  /** Constructs a decryptor from an {@link RsaKeyPair}, defaulting to {@link DEV_RSA_KEYPAIR}. */
  constructor(keyPair: RsaKeyPair = DEV_RSA_KEYPAIR) {
    this.#privateExponent = keyPair.privateExponent;
    this.#modulus = keyPair.modulus;
  }

  /** Decrypts a raw big-endian RSA ciphertext block into plaintext bytes. */
  decrypt(ciphertext: Uint8Array): Uint8Array {
    if (ciphertext.length === 0) {
      return new Uint8Array(0);
    }
    const numeric = bytesToBigInt(ciphertext);
    const decrypted = modPow(numeric, this.#privateExponent, this.#modulus);
    return bigIntToBytes(decrypted);
  }
}
