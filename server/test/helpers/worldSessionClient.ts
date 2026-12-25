import net from "node:net";

import {
  CLIENT_OPCODES,
  DEV_RSA_KEYPAIR,
  IsaacCipher,
  PacketBuffer,
  REVISION_BUILD,
  SERVER_OPCODES,
  SERVER_PACKET_SIZES,
  SERVICE_SELECTOR,
  encodeBase37,
  rsaEncrypt,
} from "@open592/protocol";
import {
  GAMEFRAME_INTERFACES,
  SocketByteStream,
  WORLD_LOGIN_OPCODE,
  WORLD_LOGIN_STATUS,
} from "@open592/world";

/** Decoded server-to-client framed packet from a headless rev-592 TCP client. */
export interface DecodedServerPacket {
  /** Decoded server opcode. */
  readonly opcode: number;
  /** Raw unframed payload bytes. */
  readonly body: Uint8Array;
}

/** Active headless rev-592 TCP client session after completing service-14 login. */
export interface HeadlessClientSession {
  /** Underlying TCP socket. */
  readonly sock: net.Socket;
  /** Buffered byte reader attached to {@code sock}. */
  readonly stream: SocketByteStream;
  /** Client-to-server ISAAC cipher. */
  readonly encode: IsaacCipher;
  /** Server-to-client ISAAC cipher (+50 seed). */
  readonly decode: IsaacCipher;
  /** Assigned GPI player slot (1..2047). */
  readonly playerIndex: number;
}

/** Builds a service-14 RSA-encrypted world login payload. */
export function buildWorldLoginBody(
  username: string,
  password: string,
  keys: readonly [number, number, number, number],
  displayMode = 1,
): Uint8Array {
  const rsa = new PacketBuffer()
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

/** Reads one ISAAC-framed server packet from {@code stream}. */
export async function readServerPacket(
  stream: SocketByteStream,
  cipher: IsaacCipher,
): Promise<DecodedServerPacket> {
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

/** Reads packets until {@code targetOpcode} arrives and returns its body. */
export async function drainUntilOpcode(
  stream: SocketByteStream,
  cipher: IsaacCipher,
  targetOpcode: number,
): Promise<Uint8Array> {
  const pkt = await readServerPacket(stream, cipher);
  if (pkt.opcode === targetOpcode) {
    return pkt.body;
  }
  return drainUntilOpcode(stream, cipher, targetOpcode);
}

/** Attempts a service-14 world login, returning the session on status 2 or rejection status/extra byte. */
export async function attemptWorldLogin(
  port: number,
  username: string,
  password: string,
): Promise<
  | { readonly ok: true; readonly session: HeadlessClientSession }
  | { readonly ok: false; readonly status: number; readonly extraByte?: number }
> {
  const sock = net.createConnection({ host: "127.0.0.1", port });
  const stream = new SocketByteStream(sock);
  sock.write(new Uint8Array([SERVICE_SELECTOR.WORLD_LOGIN, 0]));
  const cont = (await stream.readExact(1))[0] ?? -1;
  if (cont !== WORLD_LOGIN_STATUS.CONTINUE) {
    sock.destroy();
    return { ok: false, status: cont };
  }
  const seed = new PacketBuffer(await stream.readExact(8)).g8();
  const keys: readonly [number, number, number, number] = [
    0x1357_2468,
    0x2468_1357,
    Number((seed >> 32n) & 0xffff_ffffn),
    Number(seed & 0xffff_ffffn),
  ];
  const body = buildWorldLoginBody(username, password, keys, 1);
  sock.write(
    new PacketBuffer().p1(WORLD_LOGIN_OPCODE.NEW).p2(body.length).pbytes(body).toUint8Array(),
  );
  const status = (await stream.readExact(1))[0] ?? -1;
  if (status !== WORLD_LOGIN_STATUS.OK) {
    let extraByte: number | undefined;
    if (status === WORLD_LOGIN_STATUS.TRANSFER_WAIT || status === 29) {
      extraByte = (await stream.readExact(1))[0];
    }
    sock.destroy();
    return extraByte === undefined ? { ok: false, status } : { ok: false, status, extraByte };
  }

  const decode = new IsaacCipher(keys.map((v) => (v + 50) >>> 0));
  const encode = new IsaacCipher(keys);
  const info = new PacketBuffer(await stream.readExact(10));
  info.skip(6);
  const playerIndex = info.g2();
  await drainUntilOpcode(stream, decode, SERVER_OPCODES.PLAYER_INFO);
  return { ok: true, session: { sock, stream, encode, decode, playerIndex } };
}

/** Sends a {@code WALK_SCENE} (opcode 71) packet on an active client session. */
export function sendWalkScene(
  session: HeadlessClientSession,
  targetX: number,
  targetZ: number,
  ctrlRun = false,
): void {
  const packet = new PacketBuffer()
    .pbytes(session.encode.encodeOpcode(CLIENT_OPCODES.WALK_SCENE))
    .p1(ctrlRun ? 1 : 0)
    .p2(targetX)
    .p2(targetZ)
    .toUint8Array();
  session.sock.write(packet);
}

/** Sends an {@code IF_BUTTON1} click on the logout button ({@code 182:6}). */
export function sendLogoutClick(session: HeadlessClientSession): void {
  const packet = new PacketBuffer()
    .pbytes(session.encode.encodeOpcode(6))
    .p4((GAMEFRAME_INTERFACES.LOGOUT << 16) | 6)
    .p2Alt1(0xffff)
    .p2Alt1(0xffff)
    .toUint8Array();
  session.sock.write(packet);
}
