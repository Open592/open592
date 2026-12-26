import http from "node:http";
import type { IncomingMessage, ServerResponse } from "node:http";

import {
  CoordinatorWebSocketServer,
  createInProcessCoordinatorClient,
} from "@open592/coordinator-api";
import type {
  InProcessCoordinatorConnection,
  ManagedCoordinatorClientOptions,
} from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import type { StaffRights } from "@open592/protocol";
import type { Open592Storage } from "@open592/storage";

import { CoordinatorService } from "./coordinatorService.ts";
import type { CoordinatorAuthMode } from "./coordinatorService.ts";

/** Options configuring a standalone or embedded {@link CoordinatorRuntime}. */
export interface CoordinatorRuntimeOptions {
  /** Authoritative SQL storage instance (SQLite or PostgreSQL). */
  readonly storage: Open592Storage;
  /** Structured logger for HTTP, WebSocket RPC, and Coordinator lifecycle events. */
  readonly logger: Logger;
  /** Authentication mode ({@code "dev-auto-create"} or {@code "strict"}). */
  readonly authMode?: CoordinatorAuthMode;
  /** Recommended world heartbeat interval in milliseconds (defaults to 5,000 ms). */
  readonly heartbeatIntervalMs?: number;
  /** Heartbeat & lease TTL in milliseconds (defaults to 15,000 ms). */
  readonly leaseTtlMs?: number;
  /** Hop-block window applied after a world crash eviction (defaults to 10,000 ms). */
  readonly evictionHopBlockMs?: number;
  /** Interval for running the background world-eviction sweeper (defaults to 2,500 ms; 0 disables timer). */
  readonly sweepIntervalMs?: number;
  /** Whether to grant default membership on newly created accounts. */
  readonly grantDefaultMembership?: boolean;
  /** Default staff rights granted to auto-provisioned accounts in {@code dev-auto-create} mode. */
  readonly defaultAccountRights?: StaffRights;
  /** Optional clock override for deterministic tests. */
  readonly now?: () => number;
  /** Optional HTTP/WebSocket RPC listener config (omit for pure in-process mode). */
  readonly rpcServer?: {
    /** Bind host (defaults to {@code 127.0.0.1}). */
    readonly host?: string;
    /** TCP port to bind (0 selects an ephemeral port). */
    readonly port: number;
    /** WebSocket RPC path (defaults to {@code "/rpc"}). */
    readonly path?: string;
    /** Optional shared bearer token required for RPC upgrades. */
    readonly authToken?: string;
  };
}

/** Bound endpoint info returned by {@link CoordinatorRuntime.start}. */
export interface StartedCoordinatorInfo {
  /** Bound TCP port for {@code /healthz} and WebSocket {@code /rpc}, or {@code undefined} in pure in-process mode. */
  readonly rpcPort: number | undefined;
  /** Migration versions applied during startup. */
  readonly appliedMigrations: readonly number[];
}

const DEFAULT_SWEEP_INTERVAL_MS = 2_500;

/** Hosts {@link CoordinatorService}, schema migrations, eviction sweeping, and optional WebSocket RPC. */
export class CoordinatorRuntime {
  readonly #options: CoordinatorRuntimeOptions;
  readonly #logger: Logger;
  readonly #service: CoordinatorService;
  #httpServer: http.Server | undefined;
  #wsServer: CoordinatorWebSocketServer | undefined;
  #sweepTimer: NodeJS.Timeout | undefined;
  #rpcPort: number | undefined;
  #started = false;

  /** Constructs the Coordinator runtime without binding sockets until {@link start}. */
  constructor(options: CoordinatorRuntimeOptions) {
    this.#options = options;
    this.#logger = options.logger;
    this.#service = new CoordinatorService({
      storage: options.storage,
      logger: options.logger.child("service"),
      ...(options.authMode === undefined ? {} : { authMode: options.authMode }),
      ...(options.heartbeatIntervalMs === undefined
        ? {}
        : { heartbeatIntervalMs: options.heartbeatIntervalMs }),
      ...(options.leaseTtlMs === undefined ? {} : { leaseTtlMs: options.leaseTtlMs }),
      ...(options.evictionHopBlockMs === undefined
        ? {}
        : { evictionHopBlockMs: options.evictionHopBlockMs }),
      ...(options.grantDefaultMembership === undefined
        ? {}
        : { grantDefaultMembership: options.grantDefaultMembership }),
      ...(options.defaultAccountRights === undefined
        ? {}
        : { defaultAccountRights: options.defaultAccountRights }),
      ...(options.now === undefined ? {} : { now: options.now }),
    });
  }

  /** Underlying authoritative {@link CoordinatorService}. */
  get service(): CoordinatorService {
    return this.#service;
  }

  /** Bound RPC HTTP/WebSocket port, or {@code undefined} if running in-process only. */
  get rpcPort(): number | undefined {
    return this.#rpcPort;
  }

  /** Creates an in-process Cap'n Web client wired directly into this runtime's Coordinator service. */
  createInProcessClient(
    options?: Omit<ManagedCoordinatorClientOptions, "createTransport">,
  ): InProcessCoordinatorConnection {
    return createInProcessCoordinatorClient(this.#service, options);
  }

  /** Applies pending SQL migrations, starts the eviction sweeper, and optionally binds WebSocket RPC. */
  async start(): Promise<StartedCoordinatorInfo> {
    if (this.#started) {
      return { rpcPort: this.#rpcPort, appliedMigrations: [] };
    }

    const appliedMigrations = await this.#options.storage.migrate();
    const sweepIntervalMs = this.#options.sweepIntervalMs ?? DEFAULT_SWEEP_INTERVAL_MS;
    if (sweepIntervalMs > 0) {
      this.#sweepTimer = setInterval(() => {
        void this.#service.sweepExpiredWorlds();
      }, sweepIntervalMs);
    }

    if (this.#options.rpcServer !== undefined) {
      const rpcConfig = this.#options.rpcServer;
      const httpServer = http.createServer((req: IncomingMessage, res: ServerResponse) => {
        this.#handleHttpRequest(req, res);
      });
      const wsServer = new CoordinatorWebSocketServer({
        server: httpServer,
        path: rpcConfig.path ?? "/rpc",
        ...(rpcConfig.authToken === undefined ? {} : { authToken: rpcConfig.authToken }),
        handler: this.#service,
      });

      await new Promise<void>((resolve, reject) => {
        const onError = (error: Error): void => {
          httpServer.off("listening", onListening);
          reject(error);
        };
        const onListening = (): void => {
          httpServer.off("error", onError);
          resolve();
        };
        httpServer.once("error", onError);
        httpServer.once("listening", onListening);
        httpServer.listen(rpcConfig.port, rpcConfig.host ?? "127.0.0.1");
      });

      const address = httpServer.address();
      this.#rpcPort =
        address !== null && typeof address !== "string" ? address.port : rpcConfig.port;
      this.#httpServer = httpServer;
      this.#wsServer = wsServer;
      this.#logger.info(
        "coordinator.listening",
        "Coordinator HTTP/WebSocket RPC server listening.",
        {
          host: rpcConfig.host ?? "127.0.0.1",
          port: this.#rpcPort,
          path: rpcConfig.path ?? "/rpc",
        },
      );
    }

    this.#started = true;
    return { rpcPort: this.#rpcPort, appliedMigrations };
  }

  /** Stops the eviction sweeper, closes HTTP/WebSocket listeners, and closes SQL storage. */
  async stop(): Promise<void> {
    if (this.#sweepTimer !== undefined) {
      clearInterval(this.#sweepTimer);
      this.#sweepTimer = undefined;
    }
    if (this.#wsServer !== undefined) {
      await this.#wsServer.close();
      this.#wsServer = undefined;
    }
    if (this.#httpServer !== undefined) {
      const server = this.#httpServer;
      this.#httpServer = undefined;
      await new Promise<void>((resolve, reject) => {
        server.close((error) => {
          if (error !== undefined) {
            reject(error);
            return;
          }
          resolve();
        });
      });
    }
    this.#rpcPort = undefined;
    this.#started = false;
    await this.#options.storage.close();
  }

  #handleHttpRequest(req: IncomingMessage, res: ServerResponse): void {
    const pathname = new URL(req.url ?? "/", "http://127.0.0.1").pathname;
    if (pathname === "/healthz") {
      const snapshot = this.#service.directory.snapshot();
      const body = JSON.stringify({
        status: "ok",
        dialect: this.#options.storage.dialect,
        worldCount: snapshot.worlds.length,
        checksum: snapshot.checksum,
      });
      res.writeHead(200, {
        "Content-Type": "application/json",
        "Content-Length": String(Buffer.byteLength(body)),
      });
      res.end(body);
      return;
    }
    res.writeHead(404);
    res.end();
  }
}
