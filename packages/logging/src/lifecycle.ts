import process from "node:process";

import type { Logger } from "./logger.ts";
import type { LogFields } from "./types.ts";

/** Standardized lifecycle event emitter tracking startup duration, uptime, and clean sink teardown. */
export class ServiceLifecycle {
  readonly #logger: Logger;
  readonly #startNanos: bigint;
  #startedNanos: bigint | undefined;

  /** Begins tracking service startup and emits {@code service.starting}. */
  constructor(logger: Logger, metadata: LogFields = {}) {
    this.#logger = logger;
    this.#startNanos = process.hrtime.bigint();
    this.#logger.info("service.starting", "Service starting.", {
      node_version: process.version,
      platform: process.platform,
      arch: process.arch,
      ...metadata,
    });
  }

  /** Records successful startup completion and emits {@code service.started}. */
  markStarted(metadata: LogFields = {}): void {
    this.#startedNanos = process.hrtime.bigint();
    const durationMs = Number(this.#startedNanos - this.#startNanos) / 1_000_000;
    this.#logger.info("service.started", "Service started.", {
      duration_ms: Number(durationMs.toFixed(3)),
      ...metadata,
    });
  }

  /** Records a fatal startup or runtime failure, flushes sinks, and emits {@code service.failed}. */
  markFailed(error: unknown, metadata: LogFields = {}): void {
    this.#logger.fatal("service.failed", "Service encountered a fatal error.", error, metadata);
    this.#logger.flush();
  }

  /** Emits {@code service.stopping} and {@code service.stopped}, then flushes and closes sinks. */
  stop(reason: string, metadata: LogFields = {}): void {
    this.#logger.info("service.stopping", "Service stopping.", { reason, ...metadata });
    const referenceNanos = this.#startedNanos ?? this.#startNanos;
    const uptimeMs = Number(process.hrtime.bigint() - referenceNanos) / 1_000_000;
    this.#logger.info("service.stopped", "Service stopped.", {
      reason,
      uptime_ms: Number(uptimeMs.toFixed(3)),
    });
    this.#logger.close();
  }
}
