export {
  computeBuildInfo,
  formatBuildTag,
  getBuildInfo,
  loadBakedBuildInfo,
} from "./build-info.ts";
export { loadLogConfigFromEnv } from "./config.ts";
export { ServiceLifecycle } from "./lifecycle.ts";
export { createLogger, formatJsonLine, Logger } from "./logger.ts";
export { ConsoleSink, MemorySink, RotatingFileSink } from "./sinks.ts";
export {
  LOG_SCHEMA_VERSION,
  LOG_SEVERITY,
  normalizeLogError,
  parseLogLevel,
  resolveEffectiveLevel,
} from "./types.ts";
export type {
  BuildInfo,
  ConsoleLogMode,
  LogConfig,
  LogContext,
  LogError,
  LogFields,
  LogFieldValue,
  LogLevel,
  LogRecord,
  LogSink,
} from "./types.ts";
export type { RotatingFileSinkOptions } from "./sinks.ts";
