import os from "node:os";
import process from "node:process";

import { getBuildInfo } from "./build-info.ts";
import { ConsoleSink, RotatingFileSink } from "./sinks.ts";
import {
  LOG_SCHEMA_VERSION,
  LOG_SEVERITY,
  normalizeLogError,
  resolveEffectiveLevel,
} from "./types.ts";
import type {
  BuildInfo,
  LogConfig,
  LogContext,
  LogError,
  LogFields,
  LogLevel,
  LogRecord,
  LogSink,
} from "./types.ts";

/** Serializes a {@link LogRecord} to a single compact JSON line without a trailing newline. */
export function formatJsonLine(record: LogRecord): string {
  return JSON.stringify(record);
}

/** Structured logger emitting canonical v1 NDJSON records to one or more {@link LogSink}s. */
export class Logger {
  readonly #service: string;
  readonly #component: string;
  readonly #defaultLevel: LogLevel;
  readonly #overrides: Readonly<Record<string, LogLevel>>;
  readonly #effectiveSeverity: number;
  readonly #sinks: readonly LogSink[];
  readonly #context: LogContext;
  readonly #pid: number;
  readonly #host: string;
  readonly #build: BuildInfo;

  /** Constructs a structured logger bound to a service, component, sinks, and optional correlation context. */
  constructor(
    service: string,
    component: string,
    defaultLevel: LogLevel,
    overrides: Readonly<Record<string, LogLevel>>,
    sinks: readonly LogSink[],
    context: LogContext = {},
    pid: number = process.pid,
    host: string = os.hostname(),
    build: BuildInfo = getBuildInfo(),
  ) {
    this.#service = service;
    this.#component = component;
    this.#defaultLevel = defaultLevel;
    this.#overrides = overrides;
    const resolvedLevel = resolveEffectiveLevel(component, defaultLevel, overrides);
    this.#effectiveSeverity = LOG_SEVERITY[resolvedLevel];
    this.#sinks = sinks;
    this.#context = context;
    this.#pid = pid;
    this.#host = host;
    this.#build = build;
  }

  /** Returns whether a record at {@code level} passes this logger's active threshold. */
  isEnabled(level: LogLevel): boolean {
    return LOG_SEVERITY[level] >= this.#effectiveSeverity;
  }

  /** Creates a child logger scoped to a sub-component and optional merged correlation context. */
  child(subComponent: string, extraContext: LogContext = {}): Logger {
    const nextComponent =
      this.#component.length > 0 ? `${this.#component}.${subComponent}` : subComponent;
    return new Logger(
      this.#service,
      nextComponent,
      this.#defaultLevel,
      this.#overrides,
      this.#sinks,
      { ...this.#context, ...extraContext },
      this.#pid,
      this.#host,
      this.#build,
    );
  }

  /** Creates a sibling logger with updated correlation context on the same component. */
  withContext(extraContext: LogContext): Logger {
    return new Logger(
      this.#service,
      this.#component,
      this.#defaultLevel,
      this.#overrides,
      this.#sinks,
      { ...this.#context, ...extraContext },
      this.#pid,
      this.#host,
      this.#build,
    );
  }

  /** Emits a structured log record at the specified severity level. */
  log(level: LogLevel, event: string, msg: string, fields?: LogFields, error?: unknown): void {
    if (!this.isEnabled(level)) {
      return;
    }

    const record: {
      schema: typeof LOG_SCHEMA_VERSION;
      ts: string;
      level: LogLevel;
      severity: number;
      service: string;
      component: string;
      event: string;
      msg: string;
      pid: number;
      host: string;
      build: BuildInfo;
      trace_id?: string;
      session_id?: string;
      tick?: number;
      fields?: LogFields;
      error?: LogError;
    } = {
      schema: LOG_SCHEMA_VERSION,
      ts: new Date().toISOString(),
      level,
      severity: LOG_SEVERITY[level],
      service: this.#service,
      component: this.#component,
      event,
      msg,
      pid: this.#pid,
      host: this.#host,
      build: this.#build,
    };

    if (this.#context.traceId !== undefined) {
      record.trace_id = this.#context.traceId;
    }
    if (this.#context.sessionId !== undefined) {
      record.session_id = this.#context.sessionId;
    }
    if (this.#context.tick !== undefined) {
      record.tick = this.#context.tick;
    }
    if (fields !== undefined && Object.keys(fields).length > 0) {
      record.fields = fields;
    }
    if (error !== undefined) {
      record.error = normalizeLogError(error);
    }

    const jsonLine = formatJsonLine(record);
    for (const sink of this.#sinks) {
      sink.write(record, jsonLine);
    }
  }

  /** Emits a trace-level diagnostic event. */
  trace(event: string, msg: string, fields?: LogFields): void {
    this.log("trace", event, msg, fields);
  }

  /** Emits a debug-level diagnostic event. */
  debug(event: string, msg: string, fields?: LogFields): void {
    this.log("debug", event, msg, fields);
  }

  /** Emits an informational lifecycle or operational event. */
  info(event: string, msg: string, fields?: LogFields): void {
    this.log("info", event, msg, fields);
  }

  /** Emits a warning event for recoverable anomalies. */
  warn(event: string, msg: string, fields?: LogFields, error?: unknown): void {
    this.log("warn", event, msg, fields, error);
  }

  /** Emits an error event with optional structured exception payload. */
  error(event: string, msg: string, error?: unknown, fields?: LogFields): void {
    this.log("error", event, msg, fields, error);
  }

  /** Emits a fatal error event indicating an unrecoverable service failure. */
  fatal(event: string, msg: string, error?: unknown, fields?: LogFields): void {
    this.log("fatal", event, msg, fields, error);
  }

  /** Flushes all attached sinks. */
  flush(): void {
    for (const sink of this.#sinks) {
      sink.flush();
    }
  }

  /** Flushes and closes all attached sinks. */
  close(): void {
    for (const sink of this.#sinks) {
      sink.close();
    }
  }
}

/** Creates a root {@link Logger} configured with rotating file and optional console sinks. */
export function createLogger(
  config: LogConfig,
  component = "lifecycle",
  extraSinks: readonly LogSink[] = [],
): Logger {
  const sinks: LogSink[] = [...extraSinks];
  if (config.logDir !== undefined && config.logDir.length > 0) {
    sinks.push(
      new RotatingFileSink({
        logDir: config.logDir,
        service: config.service,
        maxBytes: config.maxBytes,
        maxFiles: config.maxFiles,
      }),
    );
  }
  if (config.consoleMode !== "off") {
    sinks.push(new ConsoleSink(config.consoleMode));
  }
  return new Logger(
    config.service,
    component,
    config.level,
    config.overrides,
    sinks,
    {},
    process.pid,
    os.hostname(),
    config.build ?? getBuildInfo(),
  );
}
