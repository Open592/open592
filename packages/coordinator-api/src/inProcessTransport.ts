import type { CoordinatorRpcTransport } from "./contracts.ts";

interface PendingReceive {
  readonly resolve: (message: string) => void;
  readonly reject: (error: Error) => void;
}

/** Fault-injection controls attached to an in-process Cap'n Web {@link CoordinatorRpcTransport} pair. */
export interface InProcessTransportControls {
  /** Abruptly severs both sides of the transport, mirroring a dropped WebSocket. */
  disconnect(reason?: Error): void;
  /** Sets synthetic one-way message delivery latency in milliseconds (0 = microtask). */
  setLatencyMs(delayMs: number): void;
  /** When {@code true}, drops all outbound frames silently to simulate a network partition. */
  setBlackhole(enabled: boolean): void;
}

/** Paired client and server Cap'n Web {@link CoordinatorRpcTransport} endpoints linked in-memory. */
export interface InProcessTransportPair {
  /** Client-side transport passed to the RPC session. */
  readonly client: CoordinatorRpcTransport;
  /** Server-side transport passed to the RPC session. */
  readonly server: CoordinatorRpcTransport;
  /** Controls for testing disconnects, latency, and partitions deterministically. */
  readonly controls: InProcessTransportControls;
}

class QueueEndpoint implements CoordinatorRpcTransport {
  readonly encodingLevel = "string" as const;
  readonly #incoming: string[] = [];
  readonly #waiters: PendingReceive[] = [];
  #peer: QueueEndpoint | undefined;
  #closedError: Error | undefined;
  #latencyMs = 0;
  #blackhole = false;

  attachPeer(peer: QueueEndpoint): void {
    this.#peer = peer;
  }

  setLatencyMs(delayMs: number): void {
    this.#latencyMs = Math.max(0, delayMs);
  }

  setBlackhole(enabled: boolean): void {
    this.#blackhole = enabled;
  }

  send(message: string): void {
    if (this.#closedError !== undefined) {
      throw this.#closedError;
    }
    const peer = this.#peer;
    if (peer === undefined || this.#blackhole) {
      return;
    }
    const deliver = (): void => {
      peer.enqueue(message);
    };
    if (this.#latencyMs > 0) {
      setTimeout(deliver, this.#latencyMs);
    } else {
      queueMicrotask(deliver);
    }
  }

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

  abort(reason: unknown): void {
    const error =
      reason instanceof Error
        ? reason
        : new Error(typeof reason === "string" ? reason : "In-process RPC transport aborted.");
    this.failLocal(error);
    this.#peer?.failLocal(error);
  }

  enqueue(message: string): void {
    if (this.#closedError !== undefined) {
      return;
    }
    const waiter = this.#waiters.shift();
    if (waiter !== undefined) {
      waiter.resolve(message);
      return;
    }
    this.#incoming.push(message);
  }

  failLocal(error: Error): void {
    if (this.#closedError !== undefined) {
      return;
    }
    this.#closedError = error;
    while (this.#waiters.length > 0) {
      const waiter = this.#waiters.shift();
      waiter?.reject(error);
    }
  }
}

/** Creates an in-memory Cap'n Web transport pair passing exact serialized JSON strings. */
export function createInProcessTransportPair(): InProcessTransportPair {
  const client = new QueueEndpoint();
  const server = new QueueEndpoint();
  client.attachPeer(server);
  server.attachPeer(client);

  return {
    client,
    server,
    controls: {
      disconnect(reason?: Error): void {
        const error = reason ?? new Error("In-process RPC transport disconnected.");
        client.failLocal(error);
        server.failLocal(error);
      },
      setLatencyMs(delayMs: number): void {
        client.setLatencyMs(delayMs);
        server.setLatencyMs(delayMs);
      },
      setBlackhole(enabled: boolean): void {
        client.setBlackhole(enabled);
        server.setBlackhole(enabled);
      },
    },
  };
}
