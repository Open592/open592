import fs from "node:fs";
import http from "node:http";
import type { IncomingMessage, ServerResponse } from "node:http";
import path from "node:path";

import type { Logger } from "@open592/logging";

import { prepareAssetFile } from "./gameAssets.ts";
import type { PreparedAsset } from "./gameAssets.ts";
import { rewriteJavConfig } from "./javConfig.ts";

/** Configuration for the revision-592 static HTTP codebase asset server. */
export interface AssetServerOptions {
  /** Directory containing {@code ClientFiles/} artifacts. */
  readonly clientFilesDir: string;
  /** Local interface address to bind (e.g. {@code 127.0.0.1}). */
  readonly host: string;
  /** TCP port to listen on (0 selects an ephemeral port). */
  readonly port: number;
  /** Public host inserted into rewritten {@code codebase} and {@code serverlist} URLs. */
  readonly publicHost?: string;
  /** Whether served {@code jav_config.ws} advertises a members session (defaults to {@code true}). */
  readonly member?: boolean;
  /** Optional {@code param=modewhere} override (0 = LIVE, 2 = WTQA for local multi-world dev). */
  readonly modeWhere?: number;
  /** Optional {@code param=worldid} override identifying the initial entry world. */
  readonly worldId?: number;
  /** Structured logger for HTTP lifecycle and request telemetry. */
  readonly logger: Logger;
}

/** Static HTTP server serving {@code ClientFiles/} with on-the-fly native re-deflation and config rewriting. */
export class AssetServer {
  readonly #options: AssetServerOptions;
  readonly #logger: Logger;
  readonly #cache = new Map<string, PreparedAsset>();
  #server: http.Server | undefined;
  #boundPort: number;

  /** Constructs a new codebase asset server without binding a socket until {@link start}. */
  constructor(options: AssetServerOptions) {
    this.#options = options;
    this.#logger = options.logger;
    this.#boundPort = options.port;
  }

  /** Actual TCP port the HTTP server is listening on. */
  get port(): number {
    return this.#boundPort;
  }

  /** Starts listening for HTTP {@code GET} and {@code HEAD} requests and returns the bound port. */
  async start(): Promise<number> {
    if (this.#server !== undefined) {
      return this.#boundPort;
    }
    const server = http.createServer((req, res) => {
      this.#handleRequest(req, res);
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
    this.#logger.info("http.listening", "HTTP asset server listening.", {
      host: this.#options.host,
      port: this.#boundPort,
      client_files_dir: this.#options.clientFilesDir,
    });
    return this.#boundPort;
  }

  /** Stops accepting HTTP requests and closes active keep-alive connections. */
  async stop(): Promise<void> {
    const server = this.#server;
    if (server === undefined) {
      return;
    }
    this.#server = undefined;
    await new Promise<void>((resolve, reject) => {
      server.close((error) => {
        if (error !== undefined) {
          reject(error);
          return;
        }
        resolve();
      });
    });
    this.#logger.info("http.stopped", "HTTP asset server stopped.", {
      port: this.#boundPort,
    });
  }

  #handleRequest(req: IncomingMessage, res: ServerResponse): void {
    const method = req.method ?? "GET";
    if (method !== "GET" && method !== "HEAD") {
      res.writeHead(405, { Allow: "GET, HEAD" });
      res.end();
      return;
    }

    const requestPath = new URL(req.url ?? "/", "http://127.0.0.1").pathname;
    const rawName = path.posix.basename(requestPath);
    if (rawName.length === 0 || rawName === "." || rawName === "..") {
      this.#sendNotFound(res, requestPath);
      return;
    }

    const rootDir = path.resolve(this.#options.clientFilesDir);
    const fullPath = path.resolve(rootDir, rawName);
    if (path.dirname(fullPath) !== rootDir || !fs.existsSync(fullPath)) {
      this.#sendNotFound(res, requestPath);
      return;
    }

    let stat: fs.Stats;
    try {
      stat = fs.statSync(fullPath);
    } catch {
      this.#sendNotFound(res, requestPath);
      return;
    }
    if (!stat.isFile()) {
      this.#sendNotFound(res, requestPath);
      return;
    }

    try {
      const prepared = this.#loadPrepared(fullPath, rawName);
      let payload = prepared.bytes;
      let appliedRewrites: readonly string[] = [];

      if (rawName === "jav_config.ws") {
        const publicHost = this.#options.publicHost ?? this.#options.host;
        const member = this.#options.member ?? true;
        const baseUrl = `http://${publicHost}:${this.#boundPort}/`;
        const rewritten = rewriteJavConfig(payload, {
          codebase: baseUrl,
          serverlist: `${baseUrl}jav_config_serverlist.ws`,
          stripSuppressSha: true,
          params: {
            sitesettings_member: member ? "1" : "0",
            advert: member ? "0" : "1",
            ...(this.#options.modeWhere === undefined
              ? {}
              : { modewhere: String(this.#options.modeWhere) }),
            ...(this.#options.worldId === undefined
              ? {}
              : { worldid: String(this.#options.worldId) }),
          },
        });
        payload = rewritten.bytes;
        appliedRewrites = rewritten.applied;
      }

      res.writeHead(200, {
        "Content-Type": "application/octet-stream",
        "Content-Length": String(payload.length),
      });
      if (method === "HEAD") {
        res.end();
      } else {
        res.end(payload);
      }

      this.#logger.debug("http.served", "Served static client asset.", {
        method,
        asset: rawName,
        bytes: payload.length,
        mode: prepared.mode,
        rewrites: appliedRewrites.join(", "),
      });
    } catch (error) {
      this.#logger.error("http.asset_error", "Failed to prepare client asset.", error, {
        asset: rawName,
      });
      res.writeHead(500);
      res.end();
    }
  }

  #loadPrepared(fullPath: string, remoteName: string): PreparedAsset {
    const cached = this.#cache.get(remoteName);
    if (cached !== undefined) {
      return cached;
    }
    const prepared = prepareAssetFile(fullPath, remoteName);
    this.#cache.set(remoteName, prepared);
    return prepared;
  }

  #sendNotFound(res: ServerResponse, requestPath: string): void {
    this.#logger.debug("http.not_found", "Requested asset was not found.", {
      path: requestPath,
    });
    res.writeHead(404);
    res.end();
  }
}
