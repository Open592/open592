import { randomBytes } from "node:crypto";
import type { Socket } from "node:net";

import type { CoordinatorClient, SessionReleaseReason } from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import {
  IsaacCipher,
  LOGIN_STATUS,
  PacketBuffer,
  REVISION_BUILD,
  WORLD_FLAGS,
  decodeBase37,
} from "@open592/protocol";
import type { RsaDecryptor, WorldMetadata } from "@open592/protocol";

import type { SocketByteStream } from "../runtime/byteStream.ts";
import { frameStyleFromDisplayMode } from "../world/gameframe.ts";
import { GameSession } from "../world/gameSession.ts";
import { profileFromCoordinatorSession } from "../world/playerProfile.ts";
import type { WorldState } from "../world/worldState.ts";

/** Revision-592 world login body opcodes. */
export const WORLD_LOGIN_OPCODE = {
  NEW: 16,
  RECONNECT: 18,
} as const;

/** Revision-592 world login handshake response status codes. */
export const WORLD_LOGIN_STATUS = {
  CONTINUE: 0,
  OK: 2,
  BAD_CREDENTIALS: 3,
  ALREADY_LOGGED_IN: 5,
  OUT_OF_DATE: 6,
  WORLD_FULL: 7,
  COULD_NOT_COMPLETE: 13,
  SERVER_UPDATING: 14,
  TRANSFER_WAIT: 21,
} as const;

/** Decrypted and seed-verified world login payload from service 14. */
export interface ParsedWorldLogin {
  /** Decoded Base37 login username. */
  readonly username: string;
  /** Decrypted plaintext password. */
  readonly password: string;
  /** Four 32-bit ISAAC seed words {@code [clientKey0, clientKey1, seedHi, seedLo]}. */
  readonly isaacSeed: readonly [number, number, number, number];
  /** Client display mode byte (1 fixed, 2 resizable, 3 fullscreen). */
  readonly displayMode: number;
  /** Client viewport width in pixels. */
  readonly width: number;
  /** Client viewport height in pixels. */
  readonly height: number;
}

/** Parses a revision-592 opcode 16/18 login body, decrypts its RSA block, and verifies the seed. */
export function parseWorldLoginBody(
  body: Uint8Array,
  expectedSeed: bigint,
  decryptor: RsaDecryptor,
): ParsedWorldLogin | undefined {
  const buf = new PacketBuffer(body);
  if (buf.remaining < 4) {
    return undefined;
  }
  const build = buf.g4();
  if (build !== REVISION_BUILD) {
    return undefined;
  }
  buf.g1();
  const displayMode = buf.g1();
  const width = buf.g2();
  const height = buf.g2();
  buf.g1();
  buf.skip(24);
  buf.gjstr();
  buf.g4();
  const prefsLen = buf.g1();
  buf.skip(prefsLen);
  buf.g2();
  buf.skip(30 * 4);

  const rsaLen = buf.g1();
  if (rsaLen > buf.remaining) {
    return undefined;
  }
  const plainBytes = decryptor.decrypt(buf.gbytes(rsaLen));
  const plain = new PacketBuffer(plainBytes);
  if (plain.remaining < 26 || plain.g1() !== 10) {
    return undefined;
  }

  const clientKey0 = plain.g4();
  const clientKey1 = plain.g4();
  const seedHi = plain.g4();
  const seedLo = plain.g4();
  const username = decodeBase37(plain.g8());
  const password = plain.gjstr();

  const echoedSeed = (BigInt(seedHi) << 32n) | BigInt(seedLo);
  if (echoedSeed !== expectedSeed) {
    return undefined;
  }

  return {
    username,
    password,
    isaacSeed: [clientKey0, clientKey1, seedHi, seedLo],
    displayMode,
    width,
    height,
  };
}

/** Lifecycle callback invoked when a world releases an active player session cleanly or on disconnect. */
export type SessionReleaseHandler = (
  session: GameSession,
  reason: SessionReleaseReason,
) => Promise<void>;

/** Configuration for serving a revision-592 service-14 world login connection. */
export interface WorldLoginOptions {
  /** Metadata identifying this world server. */
  readonly metadata: WorldMetadata;
  /** Shared world state managing collision, player slots, and ticks. */
  readonly world: WorldState;
  /** Authoritative Coordinator client for auth, lease acquisition, and saves. */
  readonly coordinator: CoordinatorClient;
  /** RSA decryptor matching the client's login public key. */
  readonly rsaDecryptor: RsaDecryptor;
  /** Flushes and releases a session lease via Coordinator. */
  readonly releaseSession: SessionReleaseHandler;
}

/** Completes the service-14 handshake, acquires a Coordinator lease, and runs {@link GameSession}. */
export async function serveWorldLoginConnection(
  stream: SocketByteStream,
  socket: Socket,
  options: WorldLoginOptions,
  logger: Logger,
): Promise<void> {
  const nameHashBytes = await stream.readExact(1);
  const nameHash = nameHashBytes[0] ?? 0;

  const seedBuf = randomBytes(8);
  const seedBytes = new Uint8Array(seedBuf.buffer, seedBuf.byteOffset, seedBuf.byteLength);
  const serverSeed = new PacketBuffer(seedBytes).g8();

  const challenge = new Uint8Array(9);
  challenge[0] = WORLD_LOGIN_STATUS.CONTINUE;
  challenge.set(seedBytes, 1);
  socket.write(challenge);

  const headerBytes = await stream.readExact(3);
  const header = new PacketBuffer(headerBytes);
  const loginType = header.g1();
  const bodySize = header.g2();

  if (loginType !== WORLD_LOGIN_OPCODE.NEW && loginType !== WORLD_LOGIN_OPCODE.RECONNECT) {
    logger.warn("login.unexpected_opcode", "Closing world login on unexpected opcode.", {
      login_type: loginType,
      name_hash: nameHash,
    });
    socket.end();
    return;
  }

  const body = await stream.readExact(bodySize);
  let parsed: ParsedWorldLogin | undefined;
  try {
    parsed = parseWorldLoginBody(body, serverSeed, options.rsaDecryptor);
  } catch {
    parsed = undefined;
  }

  if (parsed === undefined) {
    logger.warn(
      "login.rejected",
      "World login rejected due to invalid build, RSA block, or seed.",
      {
        name_hash: nameHash,
        body_size: bodySize,
      },
    );
    socket.end(new Uint8Array([WORLD_LOGIN_STATUS.COULD_NOT_COMPLETE]));
    return;
  }

  const slot = options.world.allocatePlayerSlot();
  if (slot === undefined) {
    logger.warn("login.world_full", "Rejected world login because all player slots are full.");
    socket.end(new Uint8Array([WORLD_LOGIN_STATUS.WORLD_FULL]));
    return;
  }

  const acquired = await options.coordinator.acquirePlayerSession({
    worldId: options.metadata.worldId,
    instanceId: options.metadata.instanceId,
    username: parsed.username,
    password: parsed.password,
    isReconnect: loginType === WORLD_LOGIN_OPCODE.RECONNECT,
    clientIp: socket.remoteAddress ?? "unknown",
  });

  if (!acquired.ok) {
    if (acquired.status === LOGIN_STATUS.TRANSFER_WAIT) {
      socket.end(new Uint8Array([acquired.status, Math.min(255, acquired.hopBlockSeconds ?? 1)]));
    } else if (acquired.status === LOGIN_STATUS.DISALLOWED) {
      socket.end(new Uint8Array([acquired.status, acquired.disallowReason ?? 0]));
    } else {
      socket.end(new Uint8Array([acquired.status]));
    }
    logger.info("login.coordinator_rejected", "Coordinator rejected world login.", {
      username: parsed.username,
      status: acquired.status,
    });
    return;
  }

  const decodeCipher = new IsaacCipher(parsed.isaacSeed);
  const encodeCipher = new IsaacCipher(parsed.isaacSeed.map((word) => (word + 50) >>> 0));
  const frameStyle = frameStyleFromDisplayMode(parsed.displayMode);
  const profile = profileFromCoordinatorSession(acquired.account, acquired.snapshot);

  socket.setTimeout(0);
  socket.write(new Uint8Array([WORLD_LOGIN_STATUS.OK]));

  const sessionLogger = logger.child("session", { sessionId: `p${slot}` });
  let releaseStarted = false;
  const triggerRelease = (reason: SessionReleaseReason, sendLogout: boolean): void => {
    if (releaseStarted) {
      return;
    }
    releaseStarted = true;
    void options.releaseSession(session, reason).finally(() => {
      session.forceDisconnect(sendLogout);
    });
  };

  const session = new GameSession({
    playerIndex: slot,
    profile,
    scene: options.world.createScene(),
    world: options.world,
    encodeCipher,
    decodeCipher,
    frameStyle,
    leaseEpoch: acquired.leaseEpoch,
    initialSaveSeq: acquired.saveSeq,
    isMembersWorld: (options.metadata.flags & WORLD_FLAGS.MEMBERS) !== 0,
    onRequestLogout: (): void => {
      triggerRelease("logout", true);
    },
    write: (data: Uint8Array): void => {
      if (!socket.destroyed) {
        socket.write(data);
      }
    },
    close: (): void => {
      options.world.unregisterSession(slot, session);
      socket.end();
    },
    logger: sessionLogger,
  });

  options.world.registerSession(session);
  session.sendLoginBurst();

  const leftover = stream.detach();
  const onData = (chunk: Buffer): void => {
    session.handleData(new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength));
  };
  await new Promise<void>((resolve) => {
    const cleanup = (): void => {
      socket.off("data", onData);
      socket.off("close", cleanup);
      socket.off("error", cleanup);
      options.world.unregisterSession(slot, session);
      if (!releaseStarted) {
        releaseStarted = true;
        void options.releaseSession(session, "disconnect");
      }
      sessionLogger.info("session.disconnected", "Player disconnected from world.", {
        username: profile.username,
        player_index: slot,
      });
      resolve();
    };
    socket.on("data", onData);
    socket.once("close", cleanup);
    socket.once("error", cleanup);
    if (leftover.length > 0) {
      session.handleData(leftover);
    }
  });
}
