import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { crc32, gzipSync } from "node:zlib";
import { afterEach, describe, expect, it } from "vitest";

import { DevAutoCreateAuthenticator } from "@open592/coordinator";
import { Logger, MemorySink } from "@open592/logging";
import {
  DEV_RSA_KEYPAIR,
  PacketBuffer,
  REVISION_BUILD,
  SERVICE_SELECTOR,
  WORLD_FLAGS,
} from "@open592/protocol";
import {
  ARCHIVE_COUNT,
  COMPRESSION,
  CacheStore,
  JS5_BLOCK_SIZE,
  JS5_OPCODES,
  JS5_STATUS,
  MASTER_ARCHIVE_ID,
  MapSquareStore,
  SocketByteStream,
  applyJs5Xor,
  decompressContainer,
  frameJs5GroupResponse,
  loadXteaKeysFromFile,
  wireContainer,
} from "@open592/world";

import { ClusterRuntime } from "../src/clusterRuntime.ts";

const tempDirs: string[] = [];

function createTestLogger(): Logger {
  return new Logger("server-test", "test", "fatal", {}, [new MemorySink()]);
}

function makeReferenceTableContainer(version: number, groupIds: readonly number[]): Uint8Array {
  const table = new PacketBuffer();
  table.p1(6).p4(version).p1(0).p2(groupIds.length);
  let prev = 0;
  for (const id of groupIds) {
    table.p2(id - prev);
    prev = id;
  }
  for (const id of groupIds) {
    table.p4(id + 100);
  }
  for (const id of groupIds) {
    table.p4(id + 1);
  }
  for (let i = 0; i < groupIds.length; i += 1) {
    table.p2(1);
  }
  for (let i = 0; i < groupIds.length; i += 1) {
    table.p2(0);
  }
  const payload = table.toUint8Array();
  const gz = gzipSync(payload);
  const container = new PacketBuffer(9 + gz.length);
  container.p1(COMPRESSION.GZIP).p4(gz.length).p4(payload.length).pbytes(gz);
  return container.toUint8Array();
}

function createSyntheticCache(): {
  readonly dir: string;
  readonly largeWire: Uint8Array;
  readonly smallWire: Uint8Array;
  readonly ref0Wire: Uint8Array;
} {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "open592-cache-"));
  tempDirs.push(dir);

  const sectorSize = 520;
  const sectors: Uint8Array[] = [new Uint8Array(sectorSize)];
  const idxMap = new Map<
    number,
    Map<number, { readonly length: number; readonly sector: number }>
  >();

  const writeGroup = (archive: number, group: number, data: Uint8Array): void => {
    const startSector = sectors.length;
    let offset = 0;
    let chunk = 0;
    while (offset < data.length) {
      const sector = new Uint8Array(sectorSize);
      const view = new DataView(sector.buffer);
      const take = Math.min(512, data.length - offset);
      const hasNext = offset + take < data.length;
      const nextSector = hasNext ? sectors.length + 1 : 0;
      view.setUint16(0, group, false);
      view.setUint16(2, chunk, false);
      sector[4] = (nextSector >>> 16) & 0xff;
      sector[5] = (nextSector >>> 8) & 0xff;
      sector[6] = nextSector & 0xff;
      sector[7] = archive & 0xff;
      sector.set(data.subarray(offset, offset + take), 8);
      sectors.push(sector);
      offset += take;
      chunk += 1;
    }
    let archiveEntries = idxMap.get(archive);
    if (archiveEntries === undefined) {
      archiveEntries = new Map();
      idxMap.set(archive, archiveEntries);
    }
    archiveEntries.set(group, { length: data.length, sector: startSector });
  };

  const ref0Wire = makeReferenceTableContainer(42, [0, 1]);
  writeGroup(MASTER_ARCHIVE_ID, 0, ref0Wire);

  const smallBody = new Uint8Array([10, 20, 30, 40, 50]);
  const smallWire = new PacketBuffer().p1(0).p4(smallBody.length).pbytes(smallBody).toUint8Array();
  const smallStored = new PacketBuffer().pbytes(smallWire).p2(0x1234).toUint8Array();
  writeGroup(0, 0, smallStored);

  const largeBody = new Uint8Array(1200);
  for (let i = 0; i < largeBody.length; i += 1) {
    largeBody[i] = i & 0xff;
  }
  const largeWire = new PacketBuffer().p1(0).p4(largeBody.length).pbytes(largeBody).toUint8Array();
  const largeStored = new PacketBuffer().pbytes(largeWire).p2(0x5678).toUint8Array();
  writeGroup(0, 1, largeStored);

  const dat2 = Buffer.concat(sectors);
  fs.writeFileSync(path.join(dir, "main_file_cache.dat2"), dat2);

  for (const [archive, entries] of idxMap) {
    const maxGroup = Math.max(...entries.keys());
    const idx = new Uint8Array((maxGroup + 1) * 6);
    for (const [group, entry] of entries) {
      const off = group * 6;
      idx[off] = (entry.length >>> 16) & 0xff;
      idx[off + 1] = (entry.length >>> 8) & 0xff;
      idx[off + 2] = entry.length & 0xff;
      idx[off + 3] = (entry.sector >>> 16) & 0xff;
      idx[off + 4] = (entry.sector >>> 8) & 0xff;
      idx[off + 5] = entry.sector & 0xff;
    }
    fs.writeFileSync(path.join(dir, `main_file_cache.idx${archive}`), idx);
  }

  return { dir, largeWire, smallWire, ref0Wire };
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop();
    if (dir !== undefined) {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  }
});

describe("CacheStore and JS5 protocol", () => {
  it("strips 2-byte version trailers, synthesizes master index, and frames 512-byte 0xFF blocks", () => {
    const fixture = createSyntheticCache();
    const store = new CacheStore(fixture.dir);
    try {
      const rawSmall = store.readRawGroup(0, 0);
      expect(rawSmall?.length).toBe(fixture.smallWire.length + 2);
      expect(wireContainer(rawSmall ?? new Uint8Array())).toEqual(fixture.smallWire);

      const master = store.getMasterIndex();
      expect(master.length).toBe(5 + ARCHIVE_COUNT * 8);
      const decodedMaster = decompressContainer(master);
      const masterBuf = new PacketBuffer(decodedMaster.payload);
      expect(masterBuf.g4()).toBe(crc32(fixture.ref0Wire) >>> 0);
      expect(masterBuf.g4()).toBe(42);

      const framed = frameJs5GroupResponse(0, 1, fixture.largeWire, true);
      expect(framed[0]).toBe(0);
      expect(framed[1]).toBe(0);
      expect(framed[2]).toBe(1);
      expect(framed[3]).toBe(0x80);
      expect(framed[JS5_BLOCK_SIZE]).toBe(0xff);
      expect(framed[JS5_BLOCK_SIZE * 2]).toBe(0xff);

      const xored = applyJs5Xor(framed, 0x5a);
      expect(applyJs5Xor(xored, 0x5a)).toEqual(framed);
    } finally {
      store.close();
    }
  });

  it("serves JS5 handshake, master index, 0xFF-framed prefetch, and XOR key over TCP", async () => {
    const fixture = createSyntheticCache();
    const store = new CacheStore(fixture.dir);
    const runtime = new ClusterRuntime(
      {
        host: "127.0.0.1",
        publicHost: "127.0.0.1",
        httpPort: 0,
        worlds: [{ worldId: 14, port: 0, flags: WORLD_FLAGS.MEMBERS, activity: "Open592" }],
        authenticator: new DevAutoCreateAuthenticator(),
        cacheDir: fixture.dir,
        rsaKeyPair: DEV_RSA_KEYPAIR,
        sweepIntervalMs: 0,
      },
      createTestLogger(),
    );

    const started = await runtime.start(60_000);
    const port = started.worlds[0]?.gamePort ?? 0;
    try {
      const badSock = net.createConnection({ host: "127.0.0.1", port });
      const badStream = new SocketByteStream(badSock);
      badSock.write(new PacketBuffer().p1(SERVICE_SELECTOR.JS5).p4(591).toUint8Array());
      expect((await badStream.readExact(1))[0]).toBe(JS5_STATUS.OUT_OF_DATE);
      badSock.destroy();

      const sock = net.createConnection({ host: "127.0.0.1", port });
      const stream = new SocketByteStream(sock);
      sock.write(new PacketBuffer().p1(SERVICE_SELECTOR.JS5).p4(REVISION_BUILD).toUint8Array());
      expect((await stream.readExact(1))[0]).toBe(JS5_STATUS.OK);

      sock.write(
        new PacketBuffer()
          .p1(JS5_OPCODES.CONNECTION_START)
          .p3(3)
          .p1(JS5_OPCODES.URGENT)
          .p1(255)
          .p2(255)
          .toUint8Array(),
      );
      const expectedMasterFrame = frameJs5GroupResponse(255, 255, store.getMasterIndex(), false);
      expect(await stream.readExact(expectedMasterFrame.length)).toEqual(expectedMasterFrame);

      sock.write(new PacketBuffer().p1(JS5_OPCODES.PREFETCH).p1(0).p2(1).toUint8Array());
      const expectedLargeFrame = frameJs5GroupResponse(0, 1, fixture.largeWire, true);
      expect(await stream.readExact(expectedLargeFrame.length)).toEqual(expectedLargeFrame);

      sock.write(
        new PacketBuffer()
          .p1(JS5_OPCODES.XOR_KEY)
          .p1(0x5a)
          .p2(0)
          .p1(JS5_OPCODES.URGENT)
          .p1(0)
          .p2(0)
          .toUint8Array(),
      );
      const expectedXorFrame = applyJs5Xor(
        frameJs5GroupResponse(0, 0, fixture.smallWire, false),
        0x5a,
      );
      expect(await stream.readExact(expectedXorFrame.length)).toEqual(expectedXorFrame);
      sock.destroy();
    } finally {
      await runtime.stop();
      store.close();
    }
  });

  it("verifies live 592 cache master index and Lumbridge map square when present", () => {
    const parent = path.resolve(import.meta.dirname, "..", "..", "..");
    const candidates = [
      path.join(parent, "open592-nonfree", "cache", "original"),
      path.join(parent, "file-server", "etc", "cache"),
      path.join(parent, "rs2-file-server", "cache"),
    ];
    const cacheDir = candidates.find((candidate) =>
      fs.existsSync(path.join(candidate, "main_file_cache.dat2")),
    );
    if (cacheDir === undefined) {
      return;
    }

    const store = new CacheStore(cacheDir);
    try {
      const master = store.getMasterIndex();
      expect(master.length).toBe(5 + ARCHIVE_COUNT * 8);
      expect(store.getMasterEntries().length).toBe(ARCHIVE_COUNT);

      const keysPath = [
        path.join(cacheDir, "keys.json"),
        path.join(parent, "open592-nonfree", "reference", "cache", "derived", "keys.json"),
      ].find((candidate) => fs.existsSync(candidate));
      if (keysPath !== undefined) {
        const keys = loadXteaKeysFromFile(keysPath);
        const maps = new MapSquareStore(store, keys);
        expect(maps.getTerrain(50, 50)?.flags.length).toBe(4 * 64 * 64);
        expect((maps.getLocs(50, 50)?.length ?? 0) > 1000).toBe(true);
      }
    } finally {
      store.close();
    }
  });
});
