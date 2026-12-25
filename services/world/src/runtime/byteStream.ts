import type { Socket } from "node:net";

/** Error raised when a TCP peer closes before delivering all expected bytes. */
export class ConnectionClosedError extends Error {
  /** Constructs a connection-closed error with an optional detail message. */
  constructor(message = "TCP peer closed connection") {
    super(message);
    this.name = "ConnectionClosedError";
  }
}

interface PendingRead {
  readonly mode: "exact" | "until";
  readonly count: number;
  readonly delimiter: Uint8Array;
  readonly resolve: (bytes: Uint8Array) => void;
  readonly reject: (error: Error) => void;
}

function findSequence(haystack: Uint8Array, needle: Uint8Array): number {
  if (needle.length === 0 || haystack.length < needle.length) {
    return -1;
  }
  const limit = haystack.length - needle.length;
  for (let i = 0; i <= limit; i += 1) {
    let matched = true;
    for (let j = 0; j < needle.length; j += 1) {
      if (haystack[i + j] !== needle[j]) {
        matched = false;
        break;
      }
    }
    if (matched) {
      return i;
    }
  }
  return -1;
}

/** Lossless asynchronous byte reader over a {@link Socket} supporting clean handoff to raw framing. */
export class SocketByteStream {
  readonly #socket: Socket;
  #buffer: Uint8Array = new Uint8Array(0);
  #closed = false;
  #detached = false;
  #pending: PendingRead | undefined;

  readonly #onData = (chunk: Buffer): void => {
    const view = new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength);
    this.#append(view);
    this.#tryFulfill();
  };

  readonly #onClose = (): void => {
    this.#closed = true;
    this.#failPending(new ConnectionClosedError("TCP peer closed connection"));
  };

  readonly #onError = (error: Error): void => {
    this.#closed = true;
    this.#failPending(error);
  };

  /** Attaches buffered stream listeners to {@code socket}. */
  constructor(socket: Socket) {
    this.#socket = socket;
    socket.on("data", this.#onData);
    socket.on("end", this.#onClose);
    socket.on("close", this.#onClose);
    socket.on("error", this.#onError);
  }

  /** Reads exactly {@code count} bytes, waiting across TCP chunk boundaries as needed. */
  readExact(count: number): Promise<Uint8Array> {
    if (count === 0) {
      return Promise.resolve(new Uint8Array(0));
    }
    if (this.#buffer.length >= count) {
      return Promise.resolve(this.#consume(count));
    }
    if (this.#closed) {
      return Promise.reject(new ConnectionClosedError());
    }
    return new Promise<Uint8Array>((resolve, reject) => {
      this.#pending = {
        mode: "exact",
        count,
        delimiter: new Uint8Array(0),
        resolve,
        reject,
      };
    });
  }

  /** Reads bytes up to and including {@code delimiter}, failing if {@code maxBytes} is exceeded. */
  readUntil(delimiter: Uint8Array, maxBytes: number): Promise<Uint8Array> {
    const existing = findSequence(this.#buffer, delimiter);
    if (existing !== -1) {
      return Promise.resolve(this.#consume(existing + delimiter.length));
    }
    if (this.#buffer.length >= maxBytes) {
      return Promise.reject(new RangeError(`Delimiter not found within ${maxBytes} bytes`));
    }
    if (this.#closed) {
      return Promise.reject(new ConnectionClosedError());
    }
    return new Promise<Uint8Array>((resolve, reject) => {
      this.#pending = {
        mode: "until",
        count: maxBytes,
        delimiter,
        resolve,
        reject,
      };
    });
  }

  /** Detaches listeners from the socket and returns any buffered unread bytes for protocol handoff. */
  detach(): Uint8Array {
    if (!this.#detached) {
      this.#detached = true;
      this.#socket.off("data", this.#onData);
      this.#socket.off("end", this.#onClose);
      this.#socket.off("close", this.#onClose);
      this.#socket.off("error", this.#onError);
    }
    const leftover = this.#buffer;
    this.#buffer = new Uint8Array(0);
    return leftover;
  }

  #append(chunk: Uint8Array): void {
    if (chunk.length === 0) {
      return;
    }
    const merged = new Uint8Array(this.#buffer.length + chunk.length);
    merged.set(this.#buffer, 0);
    merged.set(chunk, this.#buffer.length);
    this.#buffer = merged;
  }

  #consume(count: number): Uint8Array {
    const taken = this.#buffer.slice(0, count);
    this.#buffer = this.#buffer.slice(count);
    return taken;
  }

  #tryFulfill(): void {
    const pending = this.#pending;
    if (pending === undefined) {
      return;
    }
    if (pending.mode === "exact") {
      if (this.#buffer.length >= pending.count) {
        this.#pending = undefined;
        pending.resolve(this.#consume(pending.count));
      }
      return;
    }
    const found = findSequence(this.#buffer, pending.delimiter);
    if (found !== -1) {
      this.#pending = undefined;
      pending.resolve(this.#consume(found + pending.delimiter.length));
      return;
    }
    if (this.#buffer.length >= pending.count) {
      this.#pending = undefined;
      pending.reject(new RangeError(`Delimiter not found within ${pending.count} bytes`));
    }
  }

  #failPending(error: Error): void {
    const pending = this.#pending;
    if (pending !== undefined) {
      this.#pending = undefined;
      pending.reject(error);
    }
  }
}
