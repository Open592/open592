import net from "node:net";

import {
  ACCOUNT_CREATION_STATUS,
  DEV_RSA_KEYPAIR,
  PacketBuffer,
  REVISION_BUILD,
  SERVICE_SELECTOR,
  decodeBase37,
  encodeBase37,
  rsaEncrypt,
  xteaEncryptRaw,
} from "@open592/protocol";
import type { XteaKey } from "@open592/protocol";
import { SocketByteStream } from "@open592/world";

/** Parsed response from a revision-592 service-23 {@code REQUEST_WORLDLIST} probe. */
export interface ParsedWorldList {
  /** Whether metadata (locations, world flags, hosts) was included (1) or delta-only (0). */
  readonly metadataIncluded: number;
  /** Directory checksum returned when metadata was included. */
  readonly checksum: number | undefined;
  /** Player counts keyed by world ID ({@code 0xffff} means offline). */
  readonly playerCounts: ReadonlyMap<number, number>;
}

/** Probes service 23 ({@code REQUEST_WORLDLIST}) and decodes metadata flag, checksum, and player counts. */
export async function probeWorldList(port: number, lastChecksum: number): Promise<ParsedWorldList> {
  const sock = net.createConnection({ host: "127.0.0.1", port });
  const stream = new SocketByteStream(sock);
  try {
    sock.write(new PacketBuffer().p1(SERVICE_SELECTOR.WORLD_LIST).p4(lastChecksum).toUint8Array());
    const status = (await stream.readExact(1))[0];
    if (status !== 0) {
      throw new Error(`Expected world list status 0, got ${String(status)}`);
    }
    const len = new PacketBuffer(await stream.readExact(2)).g2();
    const buf = new PacketBuffer(await stream.readExact(len));
    buf.g1();
    const metadataIncluded = buf.g1();
    let checksum: number | undefined;
    const worldIds: number[] = [];
    let minWorldId = 1;
    if (metadataIncluded === 1) {
      const locationCount = buf.gSmart1Or2();
      for (let i = 0; i < locationCount; i += 1) {
        buf.gSmart1Or2();
        buf.gjstr2();
      }
      minWorldId = buf.gSmart1Or2();
      const maxId = buf.gSmart1Or2();
      const count = buf.gSmart1Or2();
      for (let i = 0; i < count; i += 1) {
        worldIds.push(minWorldId + buf.gSmart1Or2());
        buf.g1();
        buf.g4();
        buf.gjstr2();
        buf.gjstr2();
      }
      if (maxId < minWorldId) {
        throw new Error("Invalid world ID range in world list.");
      }
      checksum = buf.g4();
    }
    const counts = new Map<number, number>();
    while (buf.remaining >= 3) {
      const worldId = minWorldId + buf.gSmart1Or2();
      counts.set(worldId, buf.g2());
    }
    return { metadataIncluded, checksum, playerCounts: counts };
  } finally {
    sock.destroy();
  }
}

/** Sends a service-24 {@code CHECK_WORLD_SUITABILITY} probe and returns status plus optional redirect world. */
export async function probeLobbyLogin(
  port: number,
  username: string,
  password: string,
): Promise<{ readonly status: number; readonly worldId?: number }> {
  const sock = net.createConnection({ host: "127.0.0.1", port });
  const stream = new SocketByteStream(sock);
  try {
    const rsaPlain = new PacketBuffer()
      .p1(10)
      .p4(1)
      .p8(encodeBase37(username))
      .p4(2)
      .pjstr(password)
      .p4(3)
      .toUint8Array();
    const rsaCipher = rsaEncrypt(rsaPlain, DEV_RSA_KEYPAIR.publicExponent, DEV_RSA_KEYPAIR.modulus);
    const body = new PacketBuffer()
      .p2(REVISION_BUILD)
      .p1(rsaCipher.length)
      .pbytes(rsaCipher)
      .toUint8Array();
    sock.write(
      new PacketBuffer()
        .p1(SERVICE_SELECTOR.LOBBY_LOGIN)
        .p1(body.length)
        .pbytes(body)
        .toUint8Array(),
    );
    const status = (await stream.readExact(1))[0] ?? -1;
    if (status === 101) {
      const worldId = new PacketBuffer(await stream.readExact(2)).g2();
      return { status, worldId };
    }
    return { status };
  } finally {
    sock.destroy();
  }
}

/** Sends a service-20 {@code CHECK_DOB} request and returns the single-byte status code. */
export async function probeCheckDob(
  port: number,
  day: number,
  month: number,
  year: number,
  country: number,
): Promise<number> {
  const sock = net.createConnection({ host: "127.0.0.1", port });
  const stream = new SocketByteStream(sock);
  try {
    sock.write(
      new PacketBuffer()
        .p1(SERVICE_SELECTOR.CHECK_DOB)
        .p1(day)
        .p1(month)
        .p2(year)
        .p2(country)
        .toUint8Array(),
    );
    return (await stream.readExact(1))[0] ?? -1;
  } finally {
    sock.destroy();
  }
}

/** Sends a service-21 {@code NAME_CHECK} request and returns status plus any Base37 suggestions. */
export async function probeCheckName(
  port: number,
  username: string,
): Promise<{ readonly status: number; readonly suggestions: readonly string[] }> {
  const sock = net.createConnection({ host: "127.0.0.1", port });
  const stream = new SocketByteStream(sock);
  try {
    sock.write(
      new PacketBuffer().p1(SERVICE_SELECTOR.NAME_CHECK).p8(encodeBase37(username)).toUint8Array(),
    );
    const status = (await stream.readExact(1))[0] ?? -1;
    const suggestions: string[] = [];
    if (status === ACCOUNT_CREATION_STATUS.NAME_SUGGESTIONS) {
      const count = (await stream.readExact(1))[0] ?? 0;
      const raw = new PacketBuffer(await stream.readExact(count * 8));
      for (let i = 0; i < count; i += 1) {
        suggestions.push(decodeBase37(raw.g8()));
      }
    }
    return { status, suggestions };
  } finally {
    sock.destroy();
  }
}

/** Sends an RSA+XTEA service-22 {@code CREATE_ACCOUNT} registration and returns the status byte. */
export async function probeCreateAccount(
  port: number,
  params: {
    readonly username: string;
    readonly password: string;
    readonly email: string;
    readonly day: number;
    readonly month: number;
    readonly year: number;
    readonly country: number;
  },
): Promise<number> {
  const sock = net.createConnection({ host: "127.0.0.1", port });
  const stream = new SocketByteStream(sock);
  try {
    const key: XteaKey = [0x1122_3344, 0x5566_7788, 0x99aa_bbcc, 0xddee_ff00];
    const rsaPlain = new PacketBuffer()
      .p1(10)
      .p2(0)
      .p8(encodeBase37(params.username))
      .p4(key[0])
      .pjstr(params.password)
      .p4(key[1])
      .p2(0)
      .p1(params.day)
      .p1(params.month)
      .p4(key[2])
      .p2(params.year)
      .p2(params.country)
      .p4(key[3])
      .toUint8Array();
    const rsaCipher = rsaEncrypt(rsaPlain, DEV_RSA_KEYPAIR.publicExponent, DEV_RSA_KEYPAIR.modulus);
    const emailRaw = new PacketBuffer().pjstr(params.email).toUint8Array();
    const padded = new Uint8Array(Math.ceil(emailRaw.length / 8) * 8);
    padded.set(emailRaw);
    const xteaCipher = xteaEncryptRaw(padded, key);
    const body = new PacketBuffer()
      .p2(REVISION_BUILD)
      .p1(rsaCipher.length)
      .pbytes(rsaCipher)
      .pbytes(xteaCipher)
      .toUint8Array();
    sock.write(
      new PacketBuffer()
        .p1(SERVICE_SELECTOR.CREATE_ACCOUNT)
        .p2(body.length)
        .pbytes(body)
        .toUint8Array(),
    );
    return (await stream.readExact(1))[0] ?? -1;
  } finally {
    sock.destroy();
  }
}
