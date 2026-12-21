import type { Socket } from "node:net";

import type { Logger } from "@open592/logging";

import { decodeBase37 } from "../engine/bitBuffer.ts";
import { REVISION_BUILD } from "../engine/opcodes.ts";
import { PacketBuffer } from "../engine/packetBuffer.ts";
import type { RsaDecryptor } from "../engine/rsaDecryptor.ts";
import type { SocketByteStream } from "../runtime/byteStream.ts";

/** Revision-592 lobby login (service 24) status response codes. */
export const LOBBY_LOGIN_STATUS = {
  OUT_OF_DATE: 6,
  WORLD_FULL: 7,
  COULD_NOT_COMPLETE: 10,
  REDIRECT_WORLD: 101,
} as const;

/** Configuration for the revision-592 service-24 lobby login handler. */
export interface LobbyLoginOptions {
  /** World id returned on {@code 101} redirect to enter world login. */
  readonly worldId: number;
  /** RSA decryptor matching the client's login public key. */
  readonly rsaDecryptor: RsaDecryptor;
}

/** Decoded lobby login payload verified against build 592 and RSA magic byte 10. */
export interface ParsedLobbyLogin {
  /** Decoded Base37 username. */
  readonly username: string;
}

/** Parses and RSA-decrypts a service-24 lobby login body ({@code [u16 592][u8 rsaLen][cipher]}). */
export function parseLobbyLoginBody(
  body: Uint8Array,
  decryptor: RsaDecryptor,
): ParsedLobbyLogin | undefined {
  if (body.length < 3) {
    return undefined;
  }
  const buf = new PacketBuffer(body);
  const build = buf.g2();
  if (build !== REVISION_BUILD) {
    return undefined;
  }
  const rsaLen = buf.g1();
  if (rsaLen > buf.remaining) {
    return undefined;
  }
  const plainBytes = decryptor.decrypt(buf.gbytes(rsaLen));
  if (plainBytes.length < 18) {
    return undefined;
  }
  const plain = new PacketBuffer(plainBytes);
  if (plain.g1() !== 10) {
    return undefined;
  }
  plain.g4();
  const username = decodeBase37(plain.g8());
  plain.g4();
  plain.gjstr();
  return { username };
}

/** Handles a revision-592 lobby login request (service 24) and redirects to {@code worldId}. */
export async function serveLobbyLoginConnection(
  stream: SocketByteStream,
  socket: Socket,
  options: LobbyLoginOptions,
  logger: Logger,
): Promise<void> {
  const lenBytes = await stream.readExact(1);
  const blockLen = lenBytes[0] ?? 0;
  const body = await stream.readExact(blockLen);
  const build = body.length >= 2 ? new PacketBuffer(body).g2() : -1;

  if (build !== REVISION_BUILD) {
    logger.warn("login.lobby_bad_build", "Rejected lobby login due to build mismatch.", {
      build,
      expected_build: REVISION_BUILD,
    });
    socket.end(new Uint8Array([LOBBY_LOGIN_STATUS.OUT_OF_DATE]));
    return;
  }

  let parsed: ParsedLobbyLogin | undefined;
  try {
    parsed = parseLobbyLoginBody(body, options.rsaDecryptor);
  } catch {
    parsed = undefined;
  }

  if (parsed === undefined) {
    logger.warn("login.lobby_rsa_failed", "Failed to decrypt or verify lobby RSA block.", {
      block_len: blockLen,
    });
    socket.end(new Uint8Array([LOBBY_LOGIN_STATUS.COULD_NOT_COMPLETE]));
    return;
  }

  const reply = new PacketBuffer(3);
  reply.p1(LOBBY_LOGIN_STATUS.REDIRECT_WORLD).p2(options.worldId);
  socket.end(reply.toUint8Array());
  logger.info("login.lobby_redirect", "Accepted lobby login and redirected to world.", {
    username: parsed.username,
    world_id: options.worldId,
  });
}
