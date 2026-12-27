import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import { describe, expect, it } from "vitest";

import { DevAutoCreateAuthenticator } from "@open592/coordinator";
import {
  BitReader,
  CLIENT_OPCODES,
  DEV_RSA_KEYPAIR,
  IsaacCipher,
  MODE_WHERE,
  PacketBuffer,
  REVISION_BUILD,
  SERVER_OPCODES,
  SERVER_PACKET_SIZES,
  SERVICE_SELECTOR,
  STAFF_RIGHTS,
  WORLD_FLAGS,
  encodeBase37,
  rsaEncrypt,
} from "@open592/protocol";
import {
  CacheStore,
  ClipSource,
  GAMEFRAME_INTERFACES,
  LUMBRIDGE_SPAWN,
  SocketByteStream,
  VARP_RUN_MODE,
  WORLD_LOGIN_OPCODE,
  WORLD_LOGIN_STATUS,
  findPath,
  loadXteaKeysFromFile,
} from "@open592/world";

import { startServer } from "../src/main.ts";
import {
  defaultDevRightsForModeWhere,
  loadClusterTopologyFromEnv,
  resolveClusterPreset,
} from "../src/topology.ts";

function buildResizableLoginBody(
  username: string,
  keys: readonly [number, number, number, number],
): Uint8Array {
  const rsa = new PacketBuffer()
    .p1(10)
    .p4(keys[0])
    .p4(keys[1])
    .p4(keys[2])
    .p4(keys[3])
    .p8(encodeBase37(username))
    .pjstr("test");
  const cipher = rsaEncrypt(
    rsa.toUint8Array(),
    DEV_RSA_KEYPAIR.publicExponent,
    DEV_RSA_KEYPAIR.modulus,
  );
  const body = new PacketBuffer(256);
  body
    .p4(REVISION_BUILD)
    .p1(0)
    .p1(2)
    .p2(1024)
    .p2(768)
    .p1(0)
    .pbytes(new Uint8Array(24).fill(0xff))
    .pjstr("")
    .p4(0)
    .p1(41)
    .pbytes(new Uint8Array(41))
    .p2(0);
  for (let i = 0; i < 30; i += 1) {
    body.p4(0);
  }
  body.p1(cipher.length).pbytes(cipher);
  return body.toUint8Array();
}

async function readServerPacket(
  stream: SocketByteStream,
  cipher: IsaacCipher,
): Promise<{ readonly opcode: number; readonly body: Uint8Array }> {
  const first = (await stream.readExact(1))[0] ?? 0;
  const opcode = cipher.decodeOpcodeByte(first);
  const declared = SERVER_PACKET_SIZES.get(opcode);
  if (declared === undefined) {
    throw new Error(`Unexpected server opcode ${opcode}`);
  }
  let size = declared;
  if (declared === -1) {
    size = (await stream.readExact(1))[0] ?? 0;
  } else if (declared === -2) {
    size = new PacketBuffer(await stream.readExact(2)).g2();
  }
  return { opcode, body: await stream.readExact(size) };
}

async function drainUntil(
  stream: SocketByteStream,
  cipher: IsaacCipher,
  targetOpcode: number,
): Promise<Uint8Array> {
  const pkt = await readServerPacket(stream, cipher);
  if (pkt.opcode === targetOpcode) {
    return pkt.body;
  }
  return drainUntil(stream, cipher, targetOpcode);
}

describe("Server lifecycle, resizable gameframe, run orb, and live Lumbridge clip", () => {
  it("parses OPEN592_* env vars, presets, and boots/stops startServer with resizable frame and running", async () => {
    expect(resolveClusterPreset([], {})).toBe("wtqa-multi");
    expect(resolveClusterPreset(["--preset", "single-live"], {})).toBe("single-live");
    expect(defaultDevRightsForModeWhere(MODE_WHERE.WTQA)).toBe(STAFF_RIGHTS.JAGEX_MOD);
    expect(defaultDevRightsForModeWhere(MODE_WHERE.LOCAL)).toBe(STAFF_RIGHTS.JAGEX_MOD);
    expect(defaultDevRightsForModeWhere(MODE_WHERE.LIVE)).toBe(STAFF_RIGHTS.PLAYER);

    const wtqa = loadClusterTopologyFromEnv({
      OPEN592_HOST: "127.0.0.1",
      OPEN592_HTTP_PORT: "8123",
    });
    expect(wtqa.httpPort).toBe(8123);
    expect(wtqa.modeWhere).toBe(MODE_WHERE.WTQA);
    expect(wtqa.worlds).toHaveLength(2);

    const single = loadClusterTopologyFromEnv(
      {
        OPEN592_HOST: "127.0.0.1",
        OPEN592_HTTP_PORT: "8123",
        OPEN592_GAME_PORT: "43599",
        OPEN592_WORLD_ID: "2",
      },
      "single-live",
    );
    expect(single.modeWhere).toBe(MODE_WHERE.LIVE);
    expect(single.worlds).toEqual([
      { worldId: 2, port: 43599, flags: WORLD_FLAGS.MEMBERS, activity: "Open592" },
    ]);

    const prevConsole = process.env["OPEN592_LOG_CONSOLE"];
    const prevLogDir = process.env["OPEN592_LOG_DIR"];
    process.env["OPEN592_LOG_CONSOLE"] = "off";
    process.env["OPEN592_LOG_DIR"] = "";

    const running = await startServer({
      host: "127.0.0.1",
      publicHost: "127.0.0.1",
      httpPort: 0,
      modeWhere: MODE_WHERE.LIVE,
      worlds: [{ worldId: 14, port: 0, flags: WORLD_FLAGS.MEMBERS, activity: "Open592" }],
      authenticator: new DevAutoCreateAuthenticator(),
      rsaKeyPair: DEV_RSA_KEYPAIR,
      sweepIntervalMs: 0,
    });

    const sock = net.createConnection({
      host: "127.0.0.1",
      port: running.runtime.primaryWorld.gamePort,
    });
    const stream = new SocketByteStream(sock);
    try {
      sock.write(new Uint8Array([SERVICE_SELECTOR.WORLD_LOGIN, 0]));
      expect((await stream.readExact(1))[0]).toBe(WORLD_LOGIN_STATUS.CONTINUE);
      const seed = new PacketBuffer(await stream.readExact(8)).g8();
      const keys: readonly [number, number, number, number] = [
        0x5555_5555,
        0x6666_6666,
        Number((seed >> 32n) & 0xffff_ffffn),
        Number(seed & 0xffff_ffffn),
      ];
      const loginBody = buildResizableLoginBody("runner", keys);
      sock.write(
        new PacketBuffer()
          .p1(WORLD_LOGIN_OPCODE.NEW)
          .p2(loginBody.length)
          .pbytes(loginBody)
          .toUint8Array(),
      );
      expect((await stream.readExact(1))[0]).toBe(WORLD_LOGIN_STATUS.OK);

      const decode = new IsaacCipher(keys.map((v) => (v + 50) >>> 0));
      const encode = new IsaacCipher(keys);
      await stream.readExact(10);
      await readServerPacket(stream, decode);

      const top = await readServerPacket(stream, decode);
      expect(top.opcode).toBe(SERVER_OPCODES.IF_OPENTOP);
      const topBuf = new PacketBuffer(top.body);
      topBuf.skip(3);
      expect(topBuf.g2Alt1()).toBe(GAMEFRAME_INTERFACES.RESIZABLE);

      await drainUntil(stream, decode, SERVER_OPCODES.PLAYER_INFO);

      const runOrbClick = new PacketBuffer()
        .pbytes(encode.encodeOpcode(6))
        .p4((750 << 16) | 1)
        .p2Alt1(0xffff)
        .p2Alt1(0xffff)
        .toUint8Array();
      sock.write(runOrbClick);

      const varpBody = await drainUntil(stream, decode, SERVER_OPCODES.VARP_SMALL);
      const varpBuf = new PacketBuffer(varpBody);
      expect(varpBuf.g2()).toBe(VARP_RUN_MODE);
      expect(varpBuf.g1Alt2()).toBe(1);

      const walk = new PacketBuffer()
        .pbytes(encode.encodeOpcode(CLIENT_OPCODES.WALK_SCENE))
        .p1(0)
        .p2(LUMBRIDGE_SPAWN.x + 2)
        .p2(LUMBRIDGE_SPAWN.z)
        .toUint8Array();
      sock.write(walk);
      await drainUntil(stream, decode, SERVER_OPCODES.MINIMAP_FLAG);

      running.runtime.primaryWorld.world.tick();
      const moveGpi = await drainUntil(stream, decode, SERVER_OPCODES.PLAYER_INFO);
      const bits = new BitReader(moveGpi);
      expect(bits.readBits(1)).toBe(1);
      expect(bits.readBits(1)).toBe(1);
      expect(bits.readBits(2)).toBe(2);
      expect(bits.readBits(4)).toBe(8);
    } finally {
      sock.destroy();
      await running.stop("test_complete");
      if (prevConsole === undefined) {
        delete process.env["OPEN592_LOG_CONSOLE"];
      } else {
        process.env["OPEN592_LOG_CONSOLE"] = prevConsole;
      }
      if (prevLogDir === undefined) {
        delete process.env["OPEN592_LOG_DIR"];
      } else {
        process.env["OPEN592_LOG_DIR"] = prevLogDir;
      }
    }
  });

  it("builds a live Lumbridge collision map and routes in Lumbridge courtyard when cache is present", () => {
    const parent = path.resolve(import.meta.dirname, "..", "..", "..");
    const cacheDir = [
      path.join(parent, "open592-nonfree", "cache", "original"),
      path.join(parent, "file-server", "etc", "cache"),
      path.join(parent, "rs2-file-server", "cache"),
    ].find((candidate) => fs.existsSync(path.join(candidate, "main_file_cache.dat2")));
    const keysPath = [
      ...(cacheDir === undefined ? [] : [path.join(cacheDir, "keys.json")]),
      path.join(parent, "open592-nonfree", "reference", "cache", "derived", "keys.json"),
    ].find((candidate) => fs.existsSync(candidate));
    if (cacheDir === undefined || keysPath === undefined) {
      return;
    }

    const store = new CacheStore(cacheDir);
    try {
      const source = new ClipSource(store, loadXteaKeysFromFile(keysPath));
      const baseX = ((LUMBRIDGE_SPAWN.x >>> 3) - 6) * 8;
      const baseZ = ((LUMBRIDGE_SPAWN.z >>> 3) - 6) * 8;
      const clip = source.build(baseX, baseZ, 104);

      expect(clip.isBlocked(0, LUMBRIDGE_SPAWN.x, LUMBRIDGE_SPAWN.z)).toBe(false);
      const route = findPath(
        clip,
        0,
        LUMBRIDGE_SPAWN.x,
        LUMBRIDGE_SPAWN.z,
        LUMBRIDGE_SPAWN.x + 5,
        LUMBRIDGE_SPAWN.z,
      );
      expect(route.exact).toBe(true);
      expect(route.waypoints.length).toBeGreaterThan(0);
    } finally {
      store.close();
    }
  });
});
