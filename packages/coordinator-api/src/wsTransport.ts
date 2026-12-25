import type http from "node:http";
import { WebSocket, WebSocketServer } from "ws";
import type { RawData } from "ws";

import type { CoordinatorRpcTransport } from "./contracts.ts";

interface PendingReceive {
  readonly resolve: (message: string) => void;
  readonly reject: (error: Error) => void;
}

function rawDataToUtf8(data: RawData): string {
  if (typeof data === "string") {
    return data;
  }
  if (Buffer.isBuffer(data)) {
    return data.toString("utf8");
  }
  if (Array.isArray(data)) {
    return Buffer.concat(data).toString("utf8");
  }
  return Buffer.from(data).toString("utf8");
}

/** Cap'n Web {@link CoordinatorRpcTransport} adapter backed by a {@code ws} WebSocket connection. */
export class NodeWsRpcTransport implements CoordinatorRpcTransport {
  /** Cap'n Web string framing mode matching RFC 6455 text frames. */
  readonly encodingLevel = "string" as const;
  readonly #socket: WebSocket;
  readonly #incoming: string[] = [];
  readonly #waiters: PendingReceive[] = [];
  readonly #pendingOutbound: string[] = [];
  #closedError: Error | undefined;

  /** Wraps an open or connecting {@code ws} {@link WebSocket} as a Cap'n Web transport. */
  constructor(socket: WebSocket) {
    this.#socket = socket;

    socket.on("open", () => {
      while (this.#pendingOutbound.length > 0 && socket.readyState === WebSocket.OPEN) {
        const next = this.#pendingOutbound.shift();
        if (next !== undefined) {
          socket.send(next);
        }
      }
    });

    socket.on("message", (data: RawData) => {
      const text = rawDataToUtf8(data);
      const waiter = this.#waiters.shift();
      if (waiter === undefined) {
        this.#incoming.push(text);
      } else {
        waiter.resolve(text);
      }
    });

    socket.on("close", (code: number, reason: Buffer) => {
      const reasonText = reason.toString("utf8");
      const detail = reasonText.length > 0 ? `: ${reasonText}` : "";
      this.#fail(new Error(`WebSocket RPC closed (code ${code}${detail}).`));
    });

    socket.on("error", (error: Error) => {
      this.#fail(error);
    });
  }

  /** Sends a serialized Cap'n Web JSON frame over the WebSocket. */
  send(message: string): void {
    if (this.#closedError !== undefined) {
      throw this.#closedError;
    }
    if (this.#socket.readyState === WebSocket.OPEN) {
      this.#socket.send(message);
      return;
    }
    if (this.#socket.readyState === WebSocket.CONNECTING) {
      this.#pendingOutbound.push(message);
      return;
    }
    throw new Error("Cannot send on closed WebSocket RPC transport.");
  }

  /** Awaits the next incoming Cap'n Web JSON frame, rejecting if the socket closes. */
  receive(): Promise<string> {
    const queued = this.#incoming.shift();
    if (queued !== undefined) {
      return Promise.resolve(queued);
    }
    if (this.#closedError !== undefined) {
      return Promise.reject(this.#closedError);
    }
    return new Promise<string>((resolve, reject) => {
      this.#waiters.push({ resolve, reject });
    });
  }

  /** Aborts the RPC transport and closes the underlying WebSocket connection. */
  abort(reason: unknown): void {
    const error =
      reason instanceof Error
        ? reason
        : new Error(typeof reason === "string" ? reason : "WebSocket RPC aborted.");
    this.#fail(error);
    if (
      this.#socket.readyState === WebSocket.OPEN ||
      this.#socket.readyState === WebSocket.CONNECTING
    ) {
      this.#socket.close(1011, "RPC aborted");
    }
  }

  #fail(error: Error): void {
    if (this.#closedError !== undefined) {
      return;
    }
    this.#closedError = error;
    this.#pendingOutbound.length = 0;
    while (this.#waiters.length > 0) {
      const waiter = this.#waiters.shift();
      waiter?.reject(error);
    }
  }
}

/** Options for opening an outbound WebSocket Cap'n Web transport to a Coordinator server. */
export interface ConnectWsRpcOptions {
  /** WebSocket endpoint URL (e.g. {@code ws://127.0.0.1:43600/rpc} or {@code wss://...}). */
  readonly url: string;
  /** Optional shared bearer token transmitted in the HTTP upgrade {@code Authorization} header. */
  readonly authToken?: string;
  /** Connection timeout in milliseconds (defaults to 5,000 ms). */
  readonly connectTimeoutMs?: number;
}

/** Opens a WebSocket connection to {@code options.url} and resolves with a ready transport. */
export async function connectWsRpcTransport(
  options: ConnectWsRpcOptions,
): Promise<CoordinatorRpcTransport> {
  const timeoutMs = options.connectTimeoutMs ?? 5_000;
  const headers: Record<string, string> = {};
  if (options.authToken !== undefined && options.authToken.length > 0) {
    headers["authorization"] = `Bearer ${options.authToken}`;
  }

  const socket = new WebSocket(options.url, {
    headers,
    handshakeTimeout: timeoutMs,
  });

  await new Promise<void>((resolve, reject) => {
    const onOpen = (): void => {
      socket.off("error", onError);
      socket.off("close", onClose);
      resolve();
    };
    const onError = (error: Error): void => {
      socket.off("open", onOpen);
      socket.off("close", onClose);
      reject(error);
    };
    const onClose = (code: number): void => {
      socket.off("open", onOpen);
      socket.off("error", onError);
      reject(new Error(`WebSocket RPC handshake failed with close code ${code}.`));
    };
    socket.once("open", onOpen);
    socket.once("error", onError);
    socket.once("close", onClose);
  });

  return new NodeWsRpcTransport(socket);
}

/** Options for binding a Coordinator WebSocket RPC listener. */
export interface WsRpcServerOptions {
  /** Local interface address when binding a standalone listener (default {@code 127.0.0.1}). */
  readonly host?: string;
  /** Port to listen on (0 selects an ephemeral port). Ignored when {@link server} is supplied. */
  readonly port?: number;
  /** Optional existing HTTP/HTTPS server to attach the WebSocket upgrade listener to. */
  readonly server?: http.Server;
  /** WebSocket URL pathname (defaults to {@code "/rpc"}). */
  readonly path?: string;
  /** Optional shared bearer token required via {@code Authorization: Bearer <token>} or {@code ?token=}. */
  readonly authToken?: string;
  /** Callback invoked for each authenticated WebSocket client transport. */
  readonly onConnection: (
    transport: CoordinatorRpcTransport,
    request: http.IncomingMessage,
  ) => void;
}

function isAuthorizedUpgrade(request: http.IncomingMessage, expectedToken: string): boolean {
  const authHeader = request.headers.authorization;
  if (authHeader === `Bearer ${expectedToken}`) {
    return true;
  }
  const rawUrl = request.url ?? "";
  const parsed = new URL(rawUrl, "http://localhost");
  return parsed.searchParams.get("token") === expectedToken;
}

/** Hosts a {@code ws} {@link WebSocketServer} that adapts authenticated peers into Cap'n Web transports. */
export class WsRpcServer {
  readonly #wss: WebSocketServer;
  readonly #ownsServer: boolean;
  #boundPort: number;

  /** Creates and starts listening for WebSocket RPC upgrade connections. */
  constructor(options: WsRpcServerOptions) {
    const wsPath = options.path ?? "/rpc";
    this.#ownsServer = options.server === undefined;
    this.#boundPort = options.port ?? 0;

    this.#wss =
      options.server === undefined
        ? new WebSocketServer({
            host: options.host ?? "127.0.0.1",
            port: options.port ?? 0,
            path: wsPath,
          })
        : new WebSocketServer({ server: options.server, path: wsPath });

    this.#wss.on("connection", (socket: WebSocket, request: http.IncomingMessage) => {
      if (
        options.authToken !== undefined &&
        options.authToken.length > 0 &&
        !isAuthorizedUpgrade(request, options.authToken)
      ) {
        socket.close(1008, "Unauthorized");
        return;
      }
      options.onConnection(new NodeWsRpcTransport(socket), request);
    });
  }

  /** Resolves once the underlying WebSocket listener is bound and returns its TCP port. */
  async ready(): Promise<number> {
    if (!this.#ownsServer) {
      return this.#boundPort;
    }
    const existing = this.#wss.address();
    if (existing !== null && typeof existing !== "string") {
      this.#boundPort = existing.port;
      return this.#boundPort;
    }
    await new Promise<void>((resolve, reject) => {
      const onListening = (): void => {
        this.#wss.off("error", onError);
        resolve();
      };
      const onError = (error: Error): void => {
        this.#wss.off("listening", onListening);
        reject(error);
      };
      this.#wss.once("listening", onListening);
      this.#wss.once("error", onError);
    });
    const addr = this.#wss.address();
    if (addr !== null && typeof addr !== "string") {
      this.#boundPort = addr.port;
    }
    return this.#boundPort;
  }

  /** Bound TCP port for this WebSocket RPC server. */
  get port(): number {
    return this.#boundPort;
  }

  /** Terminates all active client sockets and closes the WebSocket listener. */
  async close(): Promise<void> {
    for (const client of this.#wss.clients) {
      client.terminate();
    }
    await new Promise<void>((resolve, reject) => {
      this.#wss.close((error) => {
        if (error !== undefined) {
          reject(error);
          return;
        }
        resolve();
      });
    });
  }
}
