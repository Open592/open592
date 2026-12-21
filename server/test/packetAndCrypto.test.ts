import { describe, expect, it } from "vitest";

import { BitReader, BitWriter, decodeBase37, encodeBase37 } from "../src/engine/bitBuffer.ts";
import { IsaacCipher } from "../src/engine/isaacCipher.ts";
import { SERVER_OPCODES } from "../src/engine/opcodes.ts";
import { PacketBuffer } from "../src/engine/packetBuffer.ts";
import { frameServerPacket, frameVarByte, frameVarShort } from "../src/engine/packetFraming.ts";
import { DEV_RSA_KEYPAIR, RsaDecryptor, rsaEncrypt } from "../src/engine/rsaDecryptor.ts";
import { xteaDecryptContainer } from "../src/engine/xtea.ts";
import type { XteaKey } from "../src/engine/xtea.ts";

function xteaEncryptContainer(data: Uint8Array, key: XteaKey, start = 5): Uint8Array {
  const words: readonly [number, number, number, number] = [
    key[0] >>> 0,
    key[1] >>> 0,
    key[2] >>> 0,
    key[3] >>> 0,
  ];
  const out = new Uint8Array(data);
  const view = new DataView(out.buffer, out.byteOffset, out.byteLength);
  const compressedLen = view.getUint32(1, false);
  const region = compressedLen + ((out[0] ?? 0) === 0 ? 0 : 4);
  const blocks = Math.trunc(Math.min(region, Math.max(0, out.length - start)) / 8);

  for (let block = 0; block < blocks; block += 1) {
    const offset = start + block * 8;
    let v0 = view.getUint32(offset, false);
    let v1 = view.getUint32(offset + 4, false);
    let sum = 0;
    for (let round = 0; round < 32; round += 1) {
      const k0 = words[sum & 3] ?? 0;
      const mix1 = (((v1 << 4) ^ (v1 >>> 5)) + v1) >>> 0;
      v0 = (v0 + ((mix1 ^ ((sum + k0) >>> 0)) >>> 0)) >>> 0;
      sum = (sum + 0x9e37_79b9) >>> 0;
      const k1 = words[(sum >>> 11) & 3] ?? 0;
      const mix0 = (((v0 << 4) ^ (v0 >>> 5)) + v0) >>> 0;
      v1 = (v1 + ((mix0 ^ ((sum + k1) >>> 0)) >>> 0)) >>> 0;
    }
    view.setUint32(offset, v0, false);
    view.setUint32(offset + 4, v1, false);
  }
  return out;
}

describe("PacketBuffer codecs", () => {
  it("round-trips all Jagex p*/g* encodings against client reader formulas", () => {
    const byteSamples = [0, 1, 42, 127, 128, 200, 255];
    for (const v of byteSamples) {
      const buf = new PacketBuffer();
      buf.p1(v).p1Alt1(v).p1Alt2(v).p1Alt3(v);
      const raw = buf.toUint8Array();
      expect(raw[0]).toBe(v);
      expect(((raw[1] ?? 0) - 128) & 0xff).toBe(v);
      expect(-(raw[2] ?? 0) & 0xff).toBe(v);
      expect((128 - (raw[3] ?? 0)) & 0xff).toBe(v);
      expect([buf.g1(), buf.g1Alt1(), buf.g1Alt2(), buf.g1Alt3()]).toEqual([v, v, v, v]);
    }

    const shortSamples = [0, 1, 255, 256, 4095, 32767, 65535];
    for (const v of shortSamples) {
      const buf = new PacketBuffer();
      buf.p2(v).p2Alt1(v).p2Alt2(v).p2Alt3(v);
      expect([buf.g2(), buf.g2Alt1(), buf.g2Alt2(), buf.g2Alt3()]).toEqual([v, v, v, v]);
    }

    const intSamples = [0, 1, 0xff, 0x1234, 0x89ab_cdef, 0xffff_ffff];
    for (const v of intSamples) {
      const buf = new PacketBuffer();
      buf.p4(v).p4Alt1(v).p4Alt2(v).p4Alt3(v);
      const raw = buf.toUint8Array();
      const b0 = raw[0] ?? 0;
      const b1 = raw[1] ?? 0;
      const b2 = raw[2] ?? 0;
      const b3 = raw[3] ?? 0;
      expect(((b0 << 24) | (b1 << 16) | (b2 << 8) | b3) >>> 0).toBe(v);
      const a1 =
        (((raw[7] ?? 0) << 24) | ((raw[6] ?? 0) << 16) | ((raw[5] ?? 0) << 8) | (raw[4] ?? 0)) >>>
        0;
      const a2 =
        (((raw[10] ?? 0) << 24) | ((raw[11] ?? 0) << 16) | ((raw[8] ?? 0) << 8) | (raw[9] ?? 0)) >>>
        0;
      const a3 =
        (((raw[13] ?? 0) << 24) |
          ((raw[12] ?? 0) << 16) |
          ((raw[15] ?? 0) << 8) |
          (raw[14] ?? 0)) >>>
        0;
      expect(a1).toBe(v);
      expect(a2).toBe(v);
      expect(a3).toBe(v);
      expect(buf.g4()).toBe(v);
    }
  });

  it("round-trips p3, p8, pSmart1Or2, CP1252 strings, and var-byte/var-short framing", () => {
    const buf = new PacketBuffer();
    buf
      .p3(0xab_cdef)
      .p8(0x1234_5678_9abc_def0n)
      .pSmart1Or2(42)
      .pSmart1Or2(1000)
      .pjstr("Hello © €592")
      .pjstr2("Open592");

    expect(buf.g3()).toBe(0xab_cdef);
    expect(buf.g8()).toBe(0x1234_5678_9abc_def0n);
    expect(buf.gSmart1Or2()).toBe(42);
    expect(buf.gSmart1Or2()).toBe(1000);
    expect(buf.gjstr()).toBe("Hello © €592");
    expect(buf.gjstr2()).toBe("Open592");
    expect(buf.remaining).toBe(0);

    const varByte = frameVarByte(new Uint8Array([1, 2, 3]));
    expect([...varByte]).toEqual([3, 1, 2, 3]);
    const varShort = frameVarShort(new Uint8Array(300));
    expect(varShort[0]).toBe(1);
    expect(varShort[1]).toBe(44);
    expect(varShort.length).toBe(302);
  });

  it("packs bits MSB-first and encodes/decodes Base37 usernames", () => {
    const writer = new BitWriter();
    writer.writeBits(0b101, 3);
    writer.writeBits(0b1, 1);
    const bytes = writer.toUint8Array();
    expect([...bytes]).toEqual([0xb0]);

    const reader = new BitReader(bytes);
    expect(reader.readBits(3)).toBe(0b101);
    expect(reader.readBits(1)).toBe(0b1);
    expect(reader.byteAlign()).toBe(1);

    expect(decodeBase37(encodeBase37("Tester"))).toBe("tester");
    expect(decodeBase37(encodeBase37("Open_592"))).toBe("open_592");
    expect(decodeBase37(0n)).toBe("");
  });
});

describe("IsaacCipher, RsaDecryptor, and XTEA", () => {
  it("generates matching ISAAC streams across refill boundaries and frames opcodes", () => {
    const seed = [0x1111_1111, 0x2222_2222, 0x3333_3333, 0x4444_4444];
    const sender = new IsaacCipher(seed);
    const receiver = new IsaacCipher(seed);

    for (let i = 0; i < 600; i += 1) {
      const opcode = i % 110;
      const encoded = sender.encodeOpcode(opcode);
      expect(encoded.length).toBe(1);
      expect(receiver.decodeOpcodeByte(encoded[0] ?? 0)).toBe(opcode);
    }

    const encServer = new IsaacCipher(seed.map((v) => (v + 50) >>> 0));
    const decClient = new IsaacCipher(seed.map((v) => (v + 50) >>> 0));
    const framed = frameServerPacket(
      { opcode: SERVER_OPCODES.UPDATE_RUNENERGY, body: new Uint8Array([100]) },
      encServer,
    );
    expect(framed.length).toBe(2);
    expect(decClient.decodeOpcodeByte(framed[0] ?? 0)).toBe(SERVER_OPCODES.UPDATE_RUNENERGY);
    expect(framed[1]).toBe(100);
  });

  it("decrypts textbook RSA login blocks with DEV_RSA_KEYPAIR", () => {
    const plain = new PacketBuffer();
    plain
      .p1(10)
      .p4(0x1111_1111)
      .p4(0x2222_2222)
      .p4(0xaaaa_bbbb)
      .p4(0xcccc_dddd)
      .p8(encodeBase37("tester"))
      .pjstr("secret");

    const cipher = rsaEncrypt(
      plain.toUint8Array(),
      DEV_RSA_KEYPAIR.publicExponent,
      DEV_RSA_KEYPAIR.modulus,
    );
    const decryptor = new RsaDecryptor(DEV_RSA_KEYPAIR);
    const recovered = new PacketBuffer(decryptor.decrypt(cipher));

    expect(recovered.g1()).toBe(10);
    expect(recovered.g4()).toBe(0x1111_1111);
    expect(recovered.g4()).toBe(0x2222_2222);
    expect(recovered.g4()).toBe(0xaaaa_bbbb);
    expect(recovered.g4()).toBe(0xcccc_dddd);
    expect(decodeBase37(recovered.g8())).toBe("tester");
    expect(recovered.gjstr()).toBe("secret");
  });

  it("round-trips XTEA container encryption while preserving header and version trailer", () => {
    const key: XteaKey = [0x1234_5678, 0x9abc_def0, 0x0fed_cba9, 0x8765_4321];
    const container = new PacketBuffer();
    container
      .p1(0)
      .p4(16)
      .pbytes(new Uint8Array([1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16]))
      .p2(777);
    const original = container.toUint8Array();
    const encrypted = xteaEncryptContainer(original, key);
    expect(encrypted.slice(0, 5)).toEqual(original.slice(0, 5));
    expect(encrypted.slice(-2)).toEqual(original.slice(-2));
    expect(encrypted.slice(5, 21)).not.toEqual(original.slice(5, 21));

    const decrypted = xteaDecryptContainer(encrypted, key);
    expect(decrypted).toEqual(original);
  });
});
