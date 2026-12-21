/** Canonical schema version for Open592 structured log records. */
export const LOG_SCHEMA_VERSION = 1 as const;

/** Supported log level names ordered from most verbose to most severe. */
export type LogLevel = "trace" | "debug" | "info" | "warn" | "error" | "fatal";

/** OpenTelemetry-aligned numeric severity values corresponding to each {@link LogLevel}. */
export const LOG_SEVERITY: Readonly<Record<LogLevel, number>> = {
  trace: 1,
  debug: 5,
  info: 9,
  warn: 13,
  error: 17,
  fatal: 21,
};

/** Primitive values permitted inside structured log record fields. */
export type LogFieldValue = string | number | boolean | null;

/** Flat map of structured event attributes. */
export type LogFields = Readonly<Record<string, LogFieldValue>>;

/** Structured error payload serialized inside a {@link LogRecord}. */
export interface LogError {
  /** Error class or domain error identifier. */
  readonly type: string;
  /** Human-readable error message. */
  readonly message: string;
  /** Optional machine-readable error code. */
  readonly code?: string;
  /** Optional formatted stack trace. */
  readonly stack?: string;
}

/** Optional cross-service correlation context attached to log records. */
export interface LogContext {
  /** Distributed trace identifier spanning client, server, and native calls. */
  readonly traceId?: string;
  /** Session or player connection identifier. */
  readonly sessionId?: string;
  /** Monotonic server tick or client frame number. */
  readonly tick?: number;
}

/** Build and source-checkout identity embedded in every structured {@link LogRecord}. */
export interface BuildInfo {
  /** Semantic project version loaded from the repository {@code VERSION} file. */
  readonly version: string;
  /** Full git HEAD commit hash, or {@code "unknown"} outside a git checkout. */
  readonly commit: string;
  /** Whether the build checkout contained staged, unstaged, or untracked changes. */
  readonly dirty: boolean;
  /** Canonical SHA-256 content hash of the dirty checkout manifest, present only when dirty. */
  readonly dirty_hash?: string;
}

/** Canonical v1 NDJSON log record emitted across all Open592 runtimes. */
export interface LogRecord {
  /** Schema version identifier, always 1. */
  readonly schema: typeof LOG_SCHEMA_VERSION;
  /** RFC 3339 UTC timestamp string. */
  readonly ts: string;
  /** Symbolic log level name. */
  readonly level: LogLevel;
  /** OpenTelemetry-aligned numeric severity. */
  readonly severity: number;
  /** Low-cardinality process or service identifier. */
  readonly service: string;
  /** Dotted subsystem identifier. */
  readonly component: string;
  /** Low-cardinality dotted machine event key. */
  readonly event: string;
  /** Human-readable summary message. */
  readonly msg: string;
  /** Operating system process identifier. */
  readonly pid: number;
  /** Hostname where the process is executing. */
  readonly host: string;
  /** Build version, git commit, and dirty-checkout identity. */
  readonly build: BuildInfo;
  /** Optional distributed trace identifier. */
  readonly trace_id?: string;
  /** Optional player or connection session identifier. */
  readonly session_id?: string;
  /** Optional monotonic tick or frame number. */
  readonly tick?: number;
  /** Optional flat event attribute map. */
  readonly fields?: LogFields;
  /** Optional structured error detail. */
  readonly error?: LogError;
}

/** Console output mode for local development or container environments. */
export type ConsoleLogMode = "pretty" | "json" | "off";

/** Runtime configuration controlling sinks, rotation, and granular log levels. */
export interface LogConfig {
  /** Service identifier written into each record and log filename. */
  readonly service: string;
  /** Default minimum log level across all components. */
  readonly level: LogLevel;
  /** Prefix-based per-component or per-service log level overrides. */
  readonly overrides: Readonly<Record<string, LogLevel>>;
  /** Optional directory where rotating NDJSON files are stored. */
  readonly logDir?: string;
  /** Maximum size in bytes of the active log file before rotation. */
  readonly maxBytes: number;
  /** Maximum number of rotated backup files to retain. */
  readonly maxFiles: number;
  /** Console sink output format. */
  readonly consoleMode: ConsoleLogMode;
  /** Optional explicit build identity override; defaults to the active runtime build info. */
  readonly build?: BuildInfo;
}

/** Output destination receiving formatted structured log records. */
export interface LogSink {
  /** Writes a single structured log record to the sink. */
  write(record: LogRecord, jsonLine: string): void;
  /** Flushes any buffered records to durable storage. */
  flush(): void;
  /** Flushes and releases resources held by the sink. */
  close(): void;
}

/** Parses a case-insensitive log level string, returning undefined if unrecognized. */
export function parseLogLevel(raw: string | undefined): LogLevel | undefined {
  if (raw === undefined) {
    return undefined;
  }
  const normalized = raw.trim().toLowerCase();
  switch (normalized) {
    case "trace":
    case "debug":
    case "info":
    case "warn":
    case "error":
    case "fatal":
      return normalized;
    default:
      return undefined;
  }
}

/** Resolves the effective minimum {@link LogLevel} for a component using longest-prefix override rules. */
export function resolveEffectiveLevel(
  component: string,
  defaultLevel: LogLevel,
  overrides: Readonly<Record<string, LogLevel>>,
): LogLevel {
  let matchedLevel: LogLevel | undefined;
  let matchedLength = -1;

  for (const [prefix, level] of Object.entries(overrides)) {
    const exactMatch = component === prefix;
    const prefixMatch = component.startsWith(`${prefix}.`);
    if ((exactMatch || prefixMatch) && prefix.length > matchedLength) {
      matchedLevel = level;
      matchedLength = prefix.length;
    }
  }

  return matchedLevel ?? defaultLevel;
}

function readErrorCode(value: Error): string | undefined {
  if (!("code" in value)) {
    return undefined;
  }
  const maybeCode: unknown = value.code;
  if (typeof maybeCode === "string" || typeof maybeCode === "number") {
    return String(maybeCode);
  }
  return undefined;
}

/** Converts an unknown thrown value into a structured {@link LogError} object. */
export function normalizeLogError(value: unknown): LogError {
  if (value instanceof Error) {
    const code = readErrorCode(value);
    const result: {
      type: string;
      message: string;
      code?: string;
      stack?: string;
    } = {
      type: value.name.length > 0 ? value.name : "Error",
      message: value.message,
    };
    if (code !== undefined) {
      result.code = code;
    }
    if (value.stack !== undefined) {
      result.stack = value.stack;
    }
    return result;
  }
  return {
    type: typeof value,
    message: String(value),
  };
}
