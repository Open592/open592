import net from "node:net";

import { Logger, MemorySink } from "@open592/logging";
import { describe, expect, it } from "vitest";

import { BitReader, encodeBase37 } from "../src/engine/bitBuffer.ts";
import { IsaacCipher } from "../src/engine/isaacCipher.ts";
import {
  CLIENT_OPCODES,
  REVISION_BUILD,
  SERVER_OPCODES,
  SERVER_PACKET_SIZES,
  SERVICE_SELECTOR,
} from "../src/engine/opcodes.ts";
import { PacketBuffer } from "../src/engine/packetBuffer.ts";
import { DEV_RSA_KEYPAIR, rsaEncrypt } from "../src/engine/rsaDecryptor.ts";
import { LOBBY_LOGIN_STATUS } from "../src/login/lobbyLogin.ts";
import { WORLD_LOGIN_OPCODE, WORLD_LOGIN_STATUS } from "../src/login/worldLogin.ts";
import { SocketByteStream } from "../src/runtime/byteStream.ts";
import { ServerRuntime } from "../src/runtime/serverRuntime.ts";
import { GAMEFRAME_INTERFACES } from "../src/world/gameframe.ts";
import { GPI_LOGIN_BLOCK_BYTES } from "../src/world/gpi.ts";
import { LUMBRIDGE_SPAWN } from "../src/world/playerProfile.ts";

function createTestLogger(): Logger {
  return new Logger("server-test", "test", "fatal", {}, [new MemorySink()]);
}

function buildClientLoginBody(
  username: string,
  password: string,
  keys: readonly [number, number, number, number],
  displayMode: number,
): Uint8Array {
  const rsa = new PacketBuffer();
  rsa
    .p1(10)
    .p4(keys[0])
    .p4(keys[1])
    .p4(keys[2])
    .p4(keys[3])
    .p8(encodeBase37(username))
    .pjstr(password);
  const cipher = rsaEncrypt(
    rsa.toUint8Array(),
    DEV_RSA_KEYPAIR.publicExponent,
    DEV_RSA_KEYPAIR.modulus,
  );

  const body = new PacketBuffer(256);
  body
    .p4(REVISION_BUILD)
    .p1(0)
    .p1(displayMode)
    .p2(765)
    .p2(503)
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
  let opcode = cipher.decodeOpcodeByte(first);
  if (opcode >= 128) {
    const second = (await stream.readExact(1))[0] ?? 0;
    opcode = ((opcode - 128) << 8) + cipher.decodeOpcodeByte(second);
  }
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

async function readUntilOpcode(
  stream: SocketByteStream,
  cipher: IsaacCipher,
  targetOpcode: number,
  seen: Set<number>,
): Promise<Uint8Array> {
  const pkt = await readServerPacket(stream, cipher);
  seen.add(pkt.opcode);
  if (pkt.opcode === targetOpcode) {
    return pkt.body;
  }
  return readUntilOpcode(stream, cipher, targetOpcode, seen);
}

describe("Headless 592 world list, lobby login, world login, GPI, and walking", () => {
  it("handles service 23 world list and service 24 lobby redirect", async () => {
    const runtime = new ServerRuntime(
      {
        host: "127.0.0.1",
        publicHost: "127.0.0.1",
        httpPort: 0,
        gamePort: 0,
        worldId: 14,
        clientFilesDir: undefined,
        cacheDir: undefined,
        xteaKeysPath: undefined,
        rsaKeyPair: DEV_RSA_KEYPAIR,
      },
      createTestLogger(),
    );

    const started = await runtime.start(60_000);
    try {
      const wlSock = net.createConnection({ host: "127.0.0.1", port: started.gamePort });
      const wlStream = new SocketByteStream(wlSock);
      wlSock.write(new PacketBuffer().p1(SERVICE_SELECTOR.WORLD_LIST).p4(0).toUint8Array());
      expect((await wlStream.readExact(1))[0]).toBe(0);
      const wlLen = new PacketBuffer(await wlStream.readExact(2)).g2();
      const wlBuf = new PacketBuffer(await wlStream.readExact(wlLen));
      expect(wlBuf.g1()).toBe(1);
      expect(wlBuf.g1()).toBe(1);
      expect(wlBuf.gSmart1Or2()).toBe(1);
      expect(wlBuf.gSmart1Or2()).toBe(77);
      expect(wlBuf.gjstr2()).toBe("United States");
      expect(wlBuf.gSmart1Or2()).toBe(14);
      expect(wlBuf.gSmart1Or2()).toBe(14);
      wlSock.destroy();

      const lobbySock = net.createConnection({ host: "127.0.0.1", port: started.gamePort });
      const lobbyStream = new SocketByteStream(lobbySock);
      const rsaPlain = new PacketBuffer()
        .p1(10)
        .p4(1)
        .p8(encodeBase37("tester"))
        .p4(2)
        .pjstr("pass")
        .p4(3)
        .toUint8Array();
      const rsaCipher = rsaEncrypt(
        rsaPlain,
        DEV_RSA_KEYPAIR.publicExponent,
        DEV_RSA_KEYPAIR.modulus,
      );
      const lobbyPayload = new PacketBuffer()
        .p2(REVISION_BUILD)
        .p1(rsaCipher.length)
        .pbytes(rsaCipher)
        .toUint8Array();
      lobbySock.write(
        new PacketBuffer()
          .p1(SERVICE_SELECTOR.LOBBY_LOGIN)
          .p1(lobbyPayload.length)
          .pbytes(lobbyPayload)
          .toUint8Array(),
      );
      expect((await lobbyStream.readExact(1))[0]).toBe(LOBBY_LOGIN_STATUS.REDIRECT_WORLD);
      expect(new PacketBuffer(await lobbyStream.readExact(2)).g2()).toBe(14);
      lobbySock.destroy();
    } finally {
      await runtime.stop();
    }
  });

  it("completes service 14 login into Lumbridge, validates GPI world packet, walks, and handles keepalive", async () => {
    const runtime = new ServerRuntime(
      {
        host: "127.0.0.1",
        publicHost: "127.0.0.1",
        httpPort: 0,
        gamePort: 0,
        worldId: 14,
        clientFilesDir: undefined,
        cacheDir: undefined,
        xteaKeysPath: undefined,
        rsaKeyPair: DEV_RSA_KEYPAIR,
      },
      createTestLogger(),
    );

    const started = await runtime.start(60_000);
    const sock = net.createConnection({ host: "127.0.0.1", port: started.gamePort });
    const stream = new SocketByteStream(sock);
    try {
      const nameHash = Number((encodeBase37("tester") >> 16n) & 0x1fn);
      sock.write(new Uint8Array([SERVICE_SELECTOR.WORLD_LOGIN, nameHash]));
      expect((await stream.readExact(1))[0]).toBe(WORLD_LOGIN_STATUS.CONTINUE);
      const serverSeed = new PacketBuffer(await stream.readExact(8)).g8();
      const seedHi = Number((serverSeed >> 32n) & 0xffff_ffffn);
      const seedLo = Number(serverSeed & 0xffff_ffffn);
      const keys: readonly [number, number, number, number] = [
        0x1111_1111,
        0x2222_2222,
        seedHi,
        seedLo,
      ];

      const loginBody = buildClientLoginBody("tester", "test", keys, 1);
      sock.write(
        new PacketBuffer()
          .p1(WORLD_LOGIN_OPCODE.NEW)
          .p2(loginBody.length)
          .pbytes(loginBody)
          .toUint8Array(),
      );
      expect((await stream.readExact(1))[0]).toBe(WORLD_LOGIN_STATUS.OK);

      const clientDecode = new IsaacCipher(keys.map((v) => (v + 50) >>> 0));
      const clientEncode = new IsaacCipher(keys);

      const info = await stream.readExact(10);
      const infoBuf = new PacketBuffer(info);
      infoBuf.skip(6);
      expect(infoBuf.g2()).toBe(1);
      expect(infoBuf.g1()).toBe(1);
      expect(infoBuf.g1()).toBe(1);

      const worldPkt = await readServerPacket(stream, clientDecode);
      expect(worldPkt.opcode).toBe(SERVER_OPCODES.REBUILD_NORMAL);
      const expectedSquares = runtime.world
        .createScene()
        .windowSquares(LUMBRIDGE_SPAWN.x >>> 3, LUMBRIDGE_SPAWN.z >>> 3).length;
      expect(worldPkt.body.length).toBe(GPI_LOGIN_BLOCK_BYTES + 6 + 16 * expectedSquares);

      const gpiInitBits = new BitReader(worldPkt.body);
      const packedPos = gpiInitBits.readBits(30);
      expect(packedPos >>> 28).toBe(LUMBRIDGE_SPAWN.plane);
      expect((packedPos >>> 14) & 0x3fff).toBe(LUMBRIDGE_SPAWN.x);
      expect(packedPos & 0x3fff).toBe(LUMBRIDGE_SPAWN.z);

      const openTop = await readServerPacket(stream, clientDecode);
      expect(openTop.opcode).toBe(SERVER_OPCODES.IF_OPENTOP);
      const topBuf = new PacketBuffer(openTop.body);
      expect(topBuf.g1()).toBe(0);
      topBuf.g2Alt1();
      expect(topBuf.g2Alt1()).toBe(GAMEFRAME_INTERFACES.FIXED);

      const seenOpcodes = new Set<number>([worldPkt.opcode, openTop.opcode]);
      const firstGpiBody = await readUntilOpcode(
        stream,
        clientDecode,
        SERVER_OPCODES.PLAYER_INFO,
        seenOpcodes,
      );

      expect(seenOpcodes.has(SERVER_OPCODES.IF_OPENSUB)).toBe(true);
      expect(seenOpcodes.has(SERVER_OPCODES.RUNCLIENTSCRIPT)).toBe(true);
      expect(seenOpcodes.has(SERVER_OPCODES.UPDATE_STAT)).toBe(true);
      expect(seenOpcodes.has(SERVER_OPCODES.UPDATE_RUNENERGY)).toBe(true);
      expect(seenOpcodes.has(SERVER_OPCODES.MESSAGE)).toBe(true);
      expect(Buffer.from(firstGpiBody).toString("latin1")).toContain("tester");

      const keepalive17 = clientEncode.encodeOpcode(17);
      const window74 = clientEncode.encodeOpcode(CLIENT_OPCODES.WINDOW_STATUS);
      const walkOp = clientEncode.encodeOpcode(CLIENT_OPCODES.WALK_SCENE);
      const walkBody = new PacketBuffer()
        .p1(0)
        .p2(LUMBRIDGE_SPAWN.x + 1)
        .p2(LUMBRIDGE_SPAWN.z)
        .toUint8Array();
      sock.write(Buffer.concat([keepalive17, window74, walkOp, walkBody]));

      const flagSet = await readServerPacket(stream, clientDecode);
      expect(flagSet.opcode).toBe(SERVER_OPCODES.MINIMAP_FLAG);

      runtime.world.tick();
      const flagClear = await readServerPacket(stream, clientDecode);
      expect(flagClear.opcode).toBe(SERVER_OPCODES.MINIMAP_FLAG);
      const moveGpi = await readServerPacket(stream, clientDecode);
      expect(moveGpi.opcode).toBe(SERVER_OPCODES.PLAYER_INFO);
      const moveReader = new BitReader(moveGpi.body);
      expect(moveReader.readBits(1)).toBe(1);
      expect(moveReader.readBits(1)).toBe(1);
      expect(moveReader.readBits(2)).toBe(1);
      expect(moveReader.readBits(3)).toBe(4);

      runtime.world.tick();
      const idleGpi = await readServerPacket(stream, clientDecode);
      expect(idleGpi.opcode).toBe(SERVER_OPCODES.PLAYER_INFO);
      const idleReader = new BitReader(idleGpi.body);
      expect(idleReader.readBits(1)).toBe(0);
    } finally {
      sock.destroy();
      await runtime.stop();
    }
  });
});
