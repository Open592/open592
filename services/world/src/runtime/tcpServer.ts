import net from "node:net";
import type { Server, Socket } from "node:net";

import type { CoordinatorClient } from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import { SERVICE_SELECTOR } from "@open592/protocol";
import type { RsaDecryptor, WorldMetadata } from "@open592/protocol";

import type { CacheStore } from "../cache/cacheStore.ts";
import { serveJaggrabConnection } from "../js5/jaggrabSession.ts";
import { serveJs5Connection } from "../js5/js5Session.ts";
import {
  serveCheckDobConnection,
  serveCheckNameConnection,
  serveCreateAccountConnection,
} from "../login/accountCreationHandler.ts";
import { serveLobbyLoginConnection } from "../login/lobbyLogin.ts";
import { serveWorldListConnection } from "../login/worldList.ts";
import { serveWorldLoginConnection } from "../login/worldLogin.ts";
import type { SessionReleaseHandler } from "../login/worldLogin.ts";
import type { WorldState } from "../world/worldState.ts";
import { ConnectionClosedError, SocketByteStream } from "./byteStream.ts";

const PRE_HANDSHAKE_TIMEOUT_MS = 30_000;

/** Construction options for the multiplexed revision-592 TCP game server. */
export interface TcpGameServerOptions {
  /** Local bind address (e.g. {@code 127.0.0.1}). */
  readonly host: string;
  /** TCP port to listen on (default 43594; 0 selects an ephemeral port). */
  readonly port: number;
  /** Metadata identifying this world server. */
  readonly metadata: WorldMetadata;
  /** Authoritative Coordinator client for auth, leases, world list, and account creation. */
  readonly coordinator: CoordinatorClient;
  /** Optional revision-592 cache store powering service 15 (JS5). */
  readonly cacheStore?: CacheStore;
  /** Optional {@code ClientFiles/} directory powering service 17 (JAGGRAB). */
  readonly clientFilesDir?: string;
  /** Shared world state powering service 14 (world login) and player counts. */
  readonly world: WorldState;
  /** RSA decryptor matching the 592 client's login public key. */
  readonly rsaDecryptor: RsaDecryptor;
  /** Flushes and releases a player session lease on logout or disconnect. */
  readonly releaseSession: SessionReleaseHandler;
  /** Structured logger for TCP connection routing and diagnostics. */
  readonly logger: Logger;
}

/** Multiplexed TCP server dispatching services 14, 15, 17, 20, 21, 22, 23, and 24. */
export class TcpGameServer {
  readonly #options: TcpGameServerOptions;
  readonly #logger: Logger;
  readonly #sockets = new Set<Socket>();
  #server: Server | undefined;
  #boundPort: number;

  /** Constructs a multiplexed game TCP server without binding until {@link start}. */
  constructor(options: TcpGameServerOptions) {
    this.#options = options;
    this.#logger = options.logger;
    this.#boundPort = options.port;
  }

  /** Actual TCP port the server is bound to. */
  get port(): number {
    return this.#boundPort;
  }

  /** Starts listening for TCP connections and returns the bound port. */
  async start(): Promise<number> {
    if (this.#server !== undefined) {
      return this.#boundPort;
    }
    const server = net.createServer((socket) => {
      this.#acceptSocket(socket);
    });
    this.#server = server;

    await new Promise<void>((resolve, reject) => {
      const onError = (error: Error): void => {
        server.off("listening", onListening);
        reject(error);
      };
      const onListening = (): void => {
        server.off("error", onError);
        resolve();
      };
      server.once("error", onError);
      server.once("listening", onListening);
      server.listen(this.#options.port, this.#options.host);
    });

    const address = server.address();
    if (address !== null && typeof address !== "string") {
      this.#boundPort = address.port;
    }
    this.#logger.info("tcp.listening", "Multiplexed TCP game server listening.", {
      host: this.#options.host,
      port: this.#boundPort,
      world_id: this.#options.metadata.worldId,
    });
    return this.#boundPort;
  }

  /** Stops accepting connections and destroys any open client sockets. */
  async stop(): Promise<void> {
    const server = this.#server;
    if (server === undefined) {
      return;
    }
    this.#server = undefined;
    for (const socket of this.#sockets) {
      socket.destroy();
    }
    this.#sockets.clear();

    await new Promise<void>((resolve, reject) => {
      server.close((error) => {
        if (error !== undefined) {
          reject(error);
          return;
        }
        resolve();
      });
    });
    this.#logger.info("tcp.stopped", "Multiplexed TCP game server stopped.", {
      port: this.#boundPort,
    });
  }

  #acceptSocket(socket: Socket): void {
    this.#sockets.add(socket);
    socket.setNoDelay(true);
    socket.setTimeout(PRE_HANDSHAKE_TIMEOUT_MS, () => {
      socket.destroy();
    });
    socket.once("close", () => {
      this.#sockets.delete(socket);
    });

    void this.#handleConnection(socket);
  }

  async #handleConnection(socket: Socket): Promise<void> {
    const remote = `${socket.remoteAddress ?? "unknown"}:${socket.remotePort ?? 0}`;
    const stream = new SocketByteStream(socket);

    try {
      const selectorBytes = await stream.readExact(1);
      const service = selectorBytes[0] ?? -1;

      if (service === SERVICE_SELECTOR.JS5) {
        if (this.#options.cacheStore === undefined) {
          this.#logger.warn("tcp.js5_unavailable", "JS5 requested without an open cache store.", {
            remote,
          });
          socket.end();
          return;
        }
        await serveJs5Connection(
          stream,
          socket,
          this.#options.cacheStore,
          this.#logger.child("js5"),
        );
        return;
      }

      if (service === SERVICE_SELECTOR.WORLD_LOGIN) {
        await serveWorldLoginConnection(
          stream,
          socket,
          {
            metadata: this.#options.metadata,
            world: this.#options.world,
            coordinator: this.#options.coordinator,
            rsaDecryptor: this.#options.rsaDecryptor,
            releaseSession: this.#options.releaseSession,
          },
          this.#logger.child("login"),
        );
        return;
      }

      if (service === SERVICE_SELECTOR.LOBBY_LOGIN) {
        await serveLobbyLoginConnection(
          stream,
          socket,
          {
            coordinator: this.#options.coordinator,
            rsaDecryptor: this.#options.rsaDecryptor,
          },
          this.#logger.child("lobby"),
        );
        return;
      }

      if (service === SERVICE_SELECTOR.WORLD_LIST) {
        await serveWorldListConnection(
          stream,
          socket,
          this.#options.coordinator,
          this.#logger.child("worldlist"),
        );
        return;
      }

      if (service === SERVICE_SELECTOR.CHECK_DOB) {
        await serveCheckDobConnection(
          stream,
          socket,
          this.#options.coordinator,
          this.#logger.child("account"),
        );
        return;
      }

      if (service === SERVICE_SELECTOR.NAME_CHECK) {
        await serveCheckNameConnection(
          stream,
          socket,
          this.#options.coordinator,
          this.#logger.child("account"),
        );
        return;
      }

      if (service === SERVICE_SELECTOR.CREATE_ACCOUNT) {
        await serveCreateAccountConnection(
          stream,
          socket,
          {
            coordinator: this.#options.coordinator,
            rsaDecryptor: this.#options.rsaDecryptor,
          },
          this.#logger.child("account"),
        );
        return;
      }

      if (service === SERVICE_SELECTOR.JAGGRAB) {
        if (this.#options.clientFilesDir === undefined) {
          this.#logger.warn(
            "tcp.jaggrab_unavailable",
            "JAGGRAB requested without a configured ClientFiles directory.",
            { remote },
          );
          socket.end();
          return;
        }
        await serveJaggrabConnection(
          stream,
          socket,
          this.#options.clientFilesDir,
          this.#logger.child("jaggrab"),
        );
        return;
      }

      this.#logger.warn("tcp.unknown_service", "Closing connection on unsupported service byte.", {
        remote,
        service,
      });
      socket.end();
    } catch (error) {
      if (!(error instanceof ConnectionClosedError)) {
        this.#logger.debug("tcp.connection_ended", "TCP connection ended with error.", {
          remote,
          reason: error instanceof Error ? error.message : String(error),
        });
      }
      if (!socket.destroyed) {
        socket.destroy();
      }
    } finally {
      stream.detach();
    }
  }
}
