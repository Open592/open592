import {
  closeSync,
  existsSync,
  fsyncSync,
  mkdirSync,
  openSync,
  renameSync,
  statSync,
  unlinkSync,
  writeSync,
} from "node:fs";
import path from "node:path";
import process from "node:process";

import type { ConsoleLogMode, LogRecord, LogSink } from "./types.ts";

/** Options configuring a {@link RotatingFileSink}. */
export interface RotatingFileSinkOptions {
  /** Directory receiving active and rotated NDJSON files. */
  readonly logDir: string;
  /** Base filename stem without extension, typically the service name. */
  readonly service: string;
  /** Maximum active file size in bytes before triggering rotation. */
  readonly maxBytes: number;
  /** Maximum number of rotated backup files to retain. */
  readonly maxFiles: number;
}

/** Size-based rotating NDJSON file sink safe on Windows, Linux, and macOS. */
export class RotatingFileSink implements LogSink {
  readonly #activePath: string;
  readonly #maxBytes: number;
  readonly #maxFiles: number;
  #fd: number | undefined;
  #currentSize = 0;

  /** Creates a rotating file sink and ensures the target log directory exists. */
  constructor(options: RotatingFileSinkOptions) {
    if (options.maxBytes <= 0) {
      throw new Error("maxBytes must be greater than zero.");
    }
    if (options.maxFiles < 0) {
      throw new Error("maxFiles must be non-negative.");
    }
    mkdirSync(options.logDir, { recursive: true });
    this.#activePath = path.join(options.logDir, `${options.service}.ndjson`);
    this.#maxBytes = options.maxBytes;
    this.#maxFiles = options.maxFiles;
    this.#openActiveFile();
  }

  /** Returns the filesystem path of the active NDJSON file. */
  get filePath(): string {
    return this.#activePath;
  }

  /** Writes a serialized JSON line, rotating files beforehand when exceeding {@code maxBytes}. */
  write(record: LogRecord, jsonLine: string): void {
    const payload = Buffer.from(`${jsonLine}\n`, "utf8");
    if (this.#currentSize > 0 && this.#currentSize + payload.byteLength > this.#maxBytes) {
      this.#rotate();
    }
    if (this.#fd === undefined) {
      this.#openActiveFile();
    }
    if (this.#fd === undefined) {
      throw new Error(`Unable to open log file: ${this.#activePath}`);
    }
    writeSync(this.#fd, payload);
    this.#currentSize += payload.byteLength;
    if (record.severity >= 17) {
      this.flush();
    }
  }

  /** Flushes buffered OS writes for the active log file descriptor. */
  flush(): void {
    if (this.#fd !== undefined) {
      fsyncSync(this.#fd);
    }
  }

  /** Flushes and closes the active file descriptor. */
  close(): void {
    if (this.#fd !== undefined) {
      try {
        fsyncSync(this.#fd);
      } finally {
        closeSync(this.#fd);
        this.#fd = undefined;
      }
    }
  }

  #openActiveFile(): void {
    this.#fd = openSync(this.#activePath, "a");
    this.#currentSize = existsSync(this.#activePath) ? statSync(this.#activePath).size : 0;
  }

  #rotatedPath(index: number): string {
    const base = this.#activePath.slice(0, -".ndjson".length);
    return `${base}.${index}.ndjson`;
  }

  #rotate(): void {
    this.close();
    if (this.#maxFiles === 0) {
      if (existsSync(this.#activePath)) {
        unlinkSync(this.#activePath);
      }
      this.#openActiveFile();
      return;
    }

    const oldestPath = this.#rotatedPath(this.#maxFiles);
    if (existsSync(oldestPath)) {
      unlinkSync(oldestPath);
    }

    for (let index = this.#maxFiles - 1; index >= 1; index -= 1) {
      const source = this.#rotatedPath(index);
      const destination = this.#rotatedPath(index + 1);
      if (existsSync(source)) {
        renameSync(source, destination);
      }
    }

    if (existsSync(this.#activePath)) {
      renameSync(this.#activePath, this.#rotatedPath(1));
    }

    this.#openActiveFile();
  }
}

/** Console log sink writing either human-readable lines or raw NDJSON to standard error. */
export class ConsoleSink implements LogSink {
  readonly #mode: Exclude<ConsoleLogMode, "off">;

  /** Creates a console sink using the specified rendering mode. */
  constructor(mode: Exclude<ConsoleLogMode, "off">) {
    this.#mode = mode;
  }

  /** Writes a formatted log record to standard error. */
  write(record: LogRecord, jsonLine: string): void {
    if (this.#mode === "json") {
      process.stderr.write(`${jsonLine}\n`);
      return;
    }
    const levelLabel = record.level.toUpperCase().padEnd(5, " ");
    const fieldsSuffix =
      record.fields !== undefined && Object.keys(record.fields).length > 0
        ? ` ${JSON.stringify(record.fields)}`
        : "";
    const errorSuffix =
      record.error === undefined ? "" : ` error=${record.error.type}:${record.error.message}`;
    const line = `${record.ts} ${levelLabel} [${record.service}/${record.component}] ${record.event}: ${record.msg}${fieldsSuffix}${errorSuffix}\n`;
    process.stderr.write(line);
  }

  /** No-op flush for synchronous stderr writes. */
  flush(): void {}

  /** No-op close for shared standard error stream. */
  close(): void {}
}

/** In-memory sink capturing structured records for deterministic unit testing. */
export class MemorySink implements LogSink {
  readonly #items: LogRecord[] = [];
  readonly #rawLines: string[] = [];

  /** Returns all captured {@link LogRecord} entries in emission order. */
  get records(): readonly LogRecord[] {
    return this.#items;
  }

  /** Returns all captured raw NDJSON lines in emission order. */
  get lines(): readonly string[] {
    return this.#rawLines;
  }

  /** Appends the record and raw JSON line into memory. */
  write(record: LogRecord, jsonLine: string): void {
    this.#items.push(record);
    this.#rawLines.push(jsonLine);
  }

  /** No-op flush for in-memory storage. */
  flush(): void {}

  /** No-op close for in-memory storage. */
  close(): void {}
}
