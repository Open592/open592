import process from "node:process";

import { parseLogLevel } from "./types.ts";
import type { ConsoleLogMode, LogConfig, LogLevel } from "./types.ts";

const DEFAULT_MAX_BYTES = 10 * 1024 * 1024;
const DEFAULT_MAX_FILES = 5;

function parseOverrides(raw: string | undefined): Readonly<Record<string, LogLevel>> {
  if (raw === undefined || raw.trim().length === 0) {
    return {};
  }
  const overrides: Record<string, LogLevel> = {};
  for (const entry of raw.split(",")) {
    const trimmed = entry.trim();
    if (trimmed.length === 0) {
      continue;
    }
    const separatorIndex = trimmed.indexOf("=");
    if (separatorIndex <= 0) {
      continue;
    }
    const prefix = trimmed.slice(0, separatorIndex).trim();
    const level = parseLogLevel(trimmed.slice(separatorIndex + 1));
    if (prefix.length > 0 && level !== undefined) {
      overrides[prefix] = level;
    }
  }
  return overrides;
}

function parseConsoleMode(raw: string | undefined): ConsoleLogMode {
  if (raw === undefined) {
    return "pretty";
  }
  const normalized = raw.trim().toLowerCase();
  if (normalized === "json" || normalized === "off" || normalized === "pretty") {
    return normalized;
  }
  return "pretty";
}

function parsePositiveInt(raw: string | undefined, fallback: number): number {
  if (raw === undefined || raw.trim().length === 0) {
    return fallback;
  }
  const parsed = Number(raw.trim());
  return Number.isSafeInteger(parsed) && parsed > 0 ? parsed : fallback;
}

function parseNonNegativeInt(raw: string | undefined, fallback: number): number {
  if (raw === undefined || raw.trim().length === 0) {
    return fallback;
  }
  const parsed = Number(raw.trim());
  return Number.isSafeInteger(parsed) && parsed >= 0 ? parsed : fallback;
}

/** Loads structured logging configuration from standard {@code OPEN592_LOG_*} environment variables. */
export function loadLogConfigFromEnv(
  service: string,
  env: Readonly<Record<string, string | undefined>> = process.env,
): LogConfig {
  const level = parseLogLevel(env["OPEN592_LOG_LEVEL"]) ?? "info";
  const overrides = parseOverrides(env["OPEN592_LOG_OVERRIDES"]);
  const logDir = env["OPEN592_LOG_DIR"] ?? "logs";
  const maxBytes = parsePositiveInt(env["OPEN592_LOG_MAX_BYTES"], DEFAULT_MAX_BYTES);
  const maxFiles = parseNonNegativeInt(env["OPEN592_LOG_MAX_FILES"], DEFAULT_MAX_FILES);
  const consoleMode = parseConsoleMode(env["OPEN592_LOG_CONSOLE"]);

  return {
    service,
    level,
    overrides,
    logDir,
    maxBytes,
    maxFiles,
    consoleMode,
  };
}
