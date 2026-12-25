import type { Socket } from "node:net";

import type { CoordinatorClient, CreateAccountRequest } from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import {
  ACCOUNT_CREATION_STATUS,
  PacketBuffer,
  REVISION_BUILD,
  decodeBase37,
  encodeBase37,
  xteaDecryptRaw,
} from "@open592/protocol";
import type { RsaDecryptor, XteaKey } from "@open592/protocol";

import type { SocketByteStream } from "../runtime/byteStream.ts";

/** Options for handling revision-592 service-22 {@code CREATE_ACCOUNT} TCP connections. */
export interface CreateAccountHandlerOptions {
  /** Authoritative Coordinator client for account registration. */
  readonly coordinator: CoordinatorClient;
  /** RSA decryptor matching the client's login public key. */
  readonly rsaDecryptor: RsaDecryptor;
}

/** Parsed revision-592 service-22 {@code CREATE_ACCOUNT} registration payload. */
export type ParsedCreateAccount = Omit<CreateAccountRequest, "clientIp">;

/** Parses and decrypts an RSA+XTEA service-22 {@code CREATE_ACCOUNT} body. */
export function parseCreateAccountBody(
  body: Uint8Array,
  decryptor: RsaDecryptor,
): ParsedCreateAccount | undefined {
  if (body.length < 4) {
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
  const plain = new PacketBuffer(plainBytes);
  if (plain.remaining < 30 || plain.g1() !== 10) {
    return undefined;
  }

  const marketingFlags = plain.g2();
  const username = decodeBase37(plain.g8());
  const k0 = plain.g4();
  const password = plain.gjstr();
  const k1 = plain.g4();
  const affiliateId = plain.g2();
  const day = plain.g1();
  const month = plain.g1();
  const k2 = plain.g4();
  const year = plain.g2();
  const country = plain.g2();
  const k3 = plain.g4();

  const xteaCipher = buf.gbytes(buf.remaining);
  const key: XteaKey = [k0, k1, k2, k3];
  const xteaPlain = xteaDecryptRaw(xteaCipher, key);
  const emailBuf = new PacketBuffer(xteaPlain);
  const email = emailBuf.gjstr();

  return {
    username,
    password,
    email,
    day,
    month,
    year,
    country,
    marketingFlags,
    affiliateId,
  };
}

/** Handles revision-592 service-20 {@code CREATE_CHECK_DOB} connections. */
export async function serveCheckDobConnection(
  stream: SocketByteStream,
  socket: Socket,
  coordinator: CoordinatorClient,
  logger: Logger,
): Promise<void> {
  const bytes = await stream.readExact(6);
  const buf = new PacketBuffer(bytes);
  const day = buf.g1();
  const month = buf.g1();
  const year = buf.g2();
  const country = buf.g2();

  const result = await coordinator.checkAccountDob({ day, month, year, country });
  socket.end(new Uint8Array([result.status]));
  logger.debug("account.check_dob", "Handled CREATE_CHECK_DOB request.", {
    status: result.status,
  });
}

/** Handles revision-592 service-21 {@code CREATE_CHECK_NAME} connections. */
export async function serveCheckNameConnection(
  stream: SocketByteStream,
  socket: Socket,
  coordinator: CoordinatorClient,
  logger: Logger,
): Promise<void> {
  const bytes = await stream.readExact(8);
  const username = decodeBase37(new PacketBuffer(bytes).g8());
  const result = await coordinator.checkAccountName({ username });

  if (result.status === ACCOUNT_CREATION_STATUS.NAME_SUGGESTIONS) {
    const count = Math.min(255, result.suggestions.length);
    const reply = new PacketBuffer(2 + count * 8);
    reply.p1(result.status).p1(count);
    for (let i = 0; i < count; i += 1) {
      reply.p8(encodeBase37(result.suggestions[i] ?? ""));
    }
    socket.end(reply.toUint8Array());
  } else {
    socket.end(new Uint8Array([result.status]));
  }
  logger.debug("account.check_name", "Handled CREATE_CHECK_NAME request.", {
    username,
    status: result.status,
    suggestions: result.suggestions.length,
  });
}

/** Handles revision-592 service-22 {@code CREATE_ACCOUNT} RSA+XTEA connections. */
export async function serveCreateAccountConnection(
  stream: SocketByteStream,
  socket: Socket,
  options: CreateAccountHandlerOptions,
  logger: Logger,
): Promise<void> {
  const lenBytes = await stream.readExact(2);
  const bodyLen = new PacketBuffer(lenBytes).g2();
  const body = await stream.readExact(bodyLen);

  let parsed: ParsedCreateAccount | undefined;
  try {
    parsed = parseCreateAccountBody(body, options.rsaDecryptor);
  } catch {
    parsed = undefined;
  }

  if (parsed === undefined) {
    logger.warn("account.create_malformed", "Rejected malformed CREATE_ACCOUNT payload.", {
      body_len: bodyLen,
    });
    socket.end(new Uint8Array([ACCOUNT_CREATION_STATUS.SERVER_BUSY]));
    return;
  }

  const result = await options.coordinator.createAccount({
    ...parsed,
    clientIp: socket.remoteAddress ?? "unknown",
  });
  socket.end(new Uint8Array([result.status]));
  logger.info("account.create", "Handled CREATE_ACCOUNT request.", {
    username: parsed.username,
    status: result.status,
  });
}
