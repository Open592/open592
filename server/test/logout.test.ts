import net from "node:net";

import { Logger, MemorySink } from "@open592/logging";
import { describe, expect, it } from "vitest";

import { encodeBase37 } from "../src/engine/bitBuffer.ts";
import { IsaacCipher } from "../src/engine/isaacCipher.ts";
import {
  REVISION_BUILD,
  SERVER_OPCODES,
  SERVER_PACKET_SIZES,
  SERVICE_SELECTOR,
} from "../src/engine/opcodes.ts";
import { PacketBuffer } from "../src/engine/packetBuffer.ts";
import { DEV_RSA_KEYPAIR, rsaEncrypt } from "../src/engine/rsaDecryptor.ts";
import { WORLD_LOGIN_OPCODE, WORLD_LOGIN_STATUS } from "../src/login/worldLogin.ts";
import { ConnectionClosedError, SocketByteStream } from "../src/runtime/byteStream.ts";
import { ServerRuntime } from "../src/runtime/serverRuntime.ts";
import { GAMEFRAME_INTERFACES, subInterfacesForStyle } from "../src/world/gameframe.ts";
import { GameSession } from "../src/world/gameSession.ts";
import { resolveGameframeButtonAction } from "../src/world/gameSessionHelpers.ts";
import { createDefaultProfile } from "../src/world/playerProfile.ts";
import { WorldState } from "../src/world/worldState.ts";

function createTestLogger(): Logger {
  return new Logger("server-test", "test", "fatal", {}, [new MemorySink()]);
}

function buildLoginBody(
  username: string,
  keys: readonly [number, number, number, number],
  displayMode: number,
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
  const body = new PacketBuffer(256)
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
  return body.p1(cipher.length).pbytes(cipher).toUint8Array();
}

function buildIfButton1(cipher: IsaacCipher, interfaceId: number, componentId: number): Uint8Array {
  return new PacketBuffer()
    .pbytes(cipher.encodeOpcode(6))
    .p4((interfaceId << 16) | componentId)
    .p2Alt1(0xffff)
    .p2Alt1(0xffff)
    .toUint8Array();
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

async function loginSession(
  port: number,
  username: string,
  displayMode: number,
): Promise<{
  readonly sock: net.Socket;
  readonly stream: SocketByteStream;
  readonly encode: IsaacCipher;
  readonly decode: IsaacCipher;
  readonly playerIndex: number;
}> {
  const sock = net.createConnection({ host: "127.0.0.1", port });
  const stream = new SocketByteStream(sock);
  sock.write(new Uint8Array([SERVICE_SELECTOR.WORLD_LOGIN, 0]));
  expect((await stream.readExact(1))[0]).toBe(WORLD_LOGIN_STATUS.CONTINUE);
  const seed = new PacketBuffer(await stream.readExact(8)).g8();
  const keys: readonly [number, number, number, number] = [
    0x1357_2468,
    0x2468_1357,
    Number((seed >> 32n) & 0xffff_ffffn),
    Number(seed & 0xffff_ffffn),
  ];
  const body = buildLoginBody(username, keys, displayMode);
  sock.write(
    new PacketBuffer().p1(WORLD_LOGIN_OPCODE.NEW).p2(body.length).pbytes(body).toUint8Array(),
  );
  expect((await stream.readExact(1))[0]).toBe(WORLD_LOGIN_STATUS.OK);

  const decode = new IsaacCipher(keys.map((v) => (v + 50) >>> 0));
  const encode = new IsaacCipher(keys);
  const infoBuf = new PacketBuffer(await stream.readExact(10));
  infoBuf.skip(6);
  const playerIndex = infoBuf.g2();

  await drainUntil(stream, decode, SERVER_OPCODES.PLAYER_INFO);
  return { sock, stream, encode, decode, playerIndex };
}

describe("Revision-592 logout tab placement, button handling, and session teardown", () => {
  it("mounts logout interface 182 into tab 99 slots (548:170 fixed, 746:51 resizable)", () => {
    expect(subInterfacesForStyle("fixed")).toContainEqual({
      parent: GAMEFRAME_INTERFACES.FIXED,
      component: 170,
      interfaceId: GAMEFRAME_INTERFACES.LOGOUT,
      label: "logout",
    });
    expect(subInterfacesForStyle("resizable")).toContainEqual({
      parent: GAMEFRAME_INTERFACES.RESIZABLE,
      component: 51,
      interfaceId: GAMEFRAME_INTERFACES.LOGOUT,
      label: "logout",
    });
  });

  it("resolves IF_BUTTON1 on 182:6 to logout and leaves X-button clicks client-side", () => {
    let seq = 0;
    const nextSeq = (): number => {
      seq += 1;
      return seq;
    };
    expect(resolveGameframeButtonAction(182, 6, 1, "fixed", 0, nextSeq)).toEqual({
      kind: "logout",
    });
    expect(resolveGameframeButtonAction(182, 6, 1, "resizable", 0, nextSeq)).toEqual({
      kind: "logout",
    });
    expect(resolveGameframeButtonAction(182, 6, 2, "fixed", 0, nextSeq)).toEqual({
      kind: "none",
    });
    expect(resolveGameframeButtonAction(548, 133, 1, "fixed", 0, nextSeq)).toEqual({
      kind: "none",
    });
    expect(resolveGameframeButtonAction(746, 168, 1, "resizable", 0, nextSeq)).toEqual({
      kind: "none",
    });
  });

  it("prevents a stale session disconnect from unregistering a new session on the same slot", () => {
    const world = new WorldState({ xteaKeys: new Map() });
    const makeSession = (name: string): GameSession => {
      const keys = [1, 2, 3, 4];
      return new GameSession({
        playerIndex: 1,
        profile: createDefaultProfile(name),
        scene: world.createScene(),
        encodeCipher: new IsaacCipher(keys.map((v) => (v + 50) >>> 0)),
        decodeCipher: new IsaacCipher(keys),
        frameStyle: "fixed",
        write: (): void => {},
        close: (): void => {},
        logger: createTestLogger(),
      });
    };

    const first = makeSession("first");
    const second = makeSession("second");
    world.registerSession(first);
    expect(world.unregisterSession(1, first)).toBe(true);
    world.registerSession(second);
    expect(world.unregisterSession(1, first)).toBe(false);
    expect(world.playerCount).toBe(1);
    expect(world.unregisterSession(1, second)).toBe(true);
    expect(world.playerCount).toBe(0);
  });

  it("emits LOGOUT (opcode 33), closes socket, frees slot, and allows immediate re-login", async () => {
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
    let firstSock: net.Socket | undefined;
    let secondSock: net.Socket | undefined;
    try {
      const first = await loginSession(started.gamePort, "tester", 1);
      firstSock = first.sock;
      expect(first.playerIndex).toBe(1);
      expect(runtime.world.playerCount).toBe(1);

      first.sock.write(buildIfButton1(first.encode, GAMEFRAME_INTERFACES.FIXED, 133));
      first.sock.write(buildIfButton1(first.encode, GAMEFRAME_INTERFACES.LOGOUT, 6));

      const logoutPkt = await readServerPacket(first.stream, first.decode);
      expect(logoutPkt.opcode).toBe(SERVER_OPCODES.LOGOUT);
      expect(logoutPkt.body.length).toBe(0);
      await expect(first.stream.readExact(1)).rejects.toThrow(ConnectionClosedError);
      expect(runtime.world.playerCount).toBe(0);

      const second = await loginSession(started.gamePort, "tester", 2);
      secondSock = second.sock;
      expect(second.playerIndex).toBe(1);
      expect(runtime.world.playerCount).toBe(1);
    } finally {
      firstSock?.destroy();
      secondSock?.destroy();
      await runtime.stop();
    }
  });
});
