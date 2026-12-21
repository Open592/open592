import type { Socket } from "node:net";

import type { Logger } from "@open592/logging";

import type { CacheStore } from "../cache/cacheStore.ts";
import { REVISION_BUILD } from "../engine/opcodes.ts";
import { PacketBuffer } from "../engine/packetBuffer.ts";
import type { SocketByteStream } from "../runtime/byteStream.ts";
import {
  applyJs5Xor,
  frameJs5GroupResponse,
  JS5_OPCODES,
  JS5_STATUS,
  parseJs5Request,
} from "./js5Protocol.ts";

class Js5StreamSession {
  readonly #socket: Socket;
  readonly #store: CacheStore;
  readonly #logger: Logger;
  #buffer: Uint8Array = new Uint8Array(0);
  #xorKey = 0;
  #servedCount = 0;
  #closed = false;

  constructor(socket: Socket, store: CacheStore, logger: Logger) {
    this.#socket = socket;
    this.#store = store;
    this.#logger = logger;
  }

  feed(chunk: Uint8Array): void {
    if (this.#closed || chunk.length === 0) {
      return;
    }
    const merged = new Uint8Array(this.#buffer.length + chunk.length);
    merged.set(this.#buffer, 0);
    merged.set(chunk, this.#buffer.length);
    this.#buffer = merged;

    let offset = 0;
    while (offset + 4 <= this.#buffer.length) {
      const request = parseJs5Request(this.#buffer.subarray(offset, offset + 4));
      offset += 4;
      if (!this.#handleRequest(request)) {
        break;
      }
    }
    if (offset > 0) {
      this.#buffer = this.#buffer.slice(offset);
    }
  }

  #handleRequest(request: ReturnType<typeof parseJs5Request>): boolean {
    if (request.opcode === JS5_OPCODES.PREFETCH || request.opcode === JS5_OPCODES.URGENT) {
      const wire = this.#store.readWireGroup(request.archive, request.group);
      if (wire === undefined) {
        this.#logger.warn(
          "js5.group_missing",
          "Requested cache group does not exist; closing stream.",
          { archive: request.archive, group: request.group },
        );
        this.#closed = true;
        this.#socket.end();
        return false;
      }
      const framed = frameJs5GroupResponse(
        request.archive,
        request.group,
        wire,
        request.opcode === JS5_OPCODES.PREFETCH,
      );
      this.#socket.write(applyJs5Xor(framed, this.#xorKey));
      this.#servedCount += 1;
      if (this.#servedCount % 200 === 0) {
        this.#logger.debug("js5.progress", "Streamed JS5 cache groups.", {
          groups_served: this.#servedCount,
        });
      }
      return true;
    }

    if (request.opcode === JS5_OPCODES.XOR_KEY) {
      this.#xorKey = request.archive & 0xff;
      this.#logger.debug("js5.xor_key", "Updated JS5 XOR obfuscation key.", {
        xor_key: this.#xorKey,
      });
      return true;
    }

    if (
      request.opcode === JS5_OPCODES.LOGGED_IN ||
      request.opcode === JS5_OPCODES.LOGGED_OUT ||
      request.opcode === JS5_OPCODES.CONNECTION_START ||
      request.opcode === JS5_OPCODES.DROP_REQUESTS
    ) {
      this.#logger.debug("js5.control", "Processed JS5 control message.", {
        opcode: request.opcode,
        payload: request.payload,
      });
      return true;
    }

    this.#logger.warn("js5.unknown_opcode", "Closing JS5 connection on unknown opcode.", {
      opcode: request.opcode,
    });
    this.#closed = true;
    this.#socket.end();
    return false;
  }
}

/** Runs a revision-592 JS5 update session on an accepted TCP connection after service byte 15. */
export async function serveJs5Connection(
  stream: SocketByteStream,
  socket: Socket,
  store: CacheStore,
  logger: Logger,
): Promise<void> {
  const buildBytes = await stream.readExact(4);
  const build = new PacketBuffer(buildBytes).g4();

  if (build !== REVISION_BUILD) {
    logger.warn("js5.handshake_rejected", "Rejected JS5 connection due to build mismatch.", {
      build,
      expected_build: REVISION_BUILD,
    });
    socket.write(new Uint8Array([JS5_STATUS.OUT_OF_DATE]));
    socket.end();
    return;
  }

  socket.write(new Uint8Array([JS5_STATUS.OK]));
  socket.setTimeout(0);
  logger.info("js5.handshake_ok", "Accepted JS5 update connection.", { build });

  const session = new Js5StreamSession(socket, store, logger);
  const leftover = stream.detach();

  await new Promise<void>((resolve) => {
    const onData = (chunk: Buffer): void => {
      session.feed(new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength));
    };
    const cleanup = (): void => {
      socket.off("data", onData);
      socket.off("close", cleanup);
      socket.off("error", cleanup);
      resolve();
    };
    socket.on("data", onData);
    socket.once("close", cleanup);
    socket.once("error", cleanup);
    session.feed(leftover);
  });
}
