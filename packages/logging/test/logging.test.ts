import { existsSync, mkdtempSync, readFileSync, rmSync } from "node:fs";
import os from "node:os";
import path from "node:path";

import { afterEach, describe, expect, it } from "vitest";

import {
  createLogger,
  loadLogConfigFromEnv,
  LOG_SCHEMA_VERSION,
  Logger,
  MemorySink,
  RotatingFileSink,
  ServiceLifecycle,
} from "../src/index.ts";

const tempDirs: string[] = [];

function createTempDir(): string {
  const dir = mkdtempSync(path.join(os.tmpdir(), "open592-log-"));
  tempDirs.push(dir);
  return dir;
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop();
    if (dir !== undefined) {
      rmSync(dir, { force: true, recursive: true });
    }
  }
});

describe("@open592/logging", () => {
  it("applies longest-prefix component overrides and correlation context", () => {
    const sink = new MemorySink();
    const root = new Logger("server", "engine", "warn", { "engine.login": "trace" }, [sink]);
    const tick = root.child("tick");
    const login = root.child("login", { sessionId: "sess-42", tick: 7 });

    tick.info("tick.skip", "Filtered out at warn.");
    login.trace("login.handshake", "Client connected.", { world: 1 });

    expect(sink.records).toHaveLength(1);
    const record = sink.records[0];
    expect(record?.schema).toBe(LOG_SCHEMA_VERSION);
    expect(record?.service).toBe("server");
    expect(record?.component).toBe("engine.login");
    expect(record?.severity).toBe(1);
    expect(record?.session_id).toBe("sess-42");
    expect(record?.tick).toBe(7);
    expect(record?.fields).toEqual({ world: 1 });
  });

  it("rotates NDJSON files cleanly when maxBytes is exceeded", () => {
    const dir = createTempDir();
    const sink = new RotatingFileSink({
      logDir: dir,
      service: "server",
      maxBytes: 250,
      maxFiles: 2,
    });
    const logger = new Logger("server", "engine", "info", {}, [sink]);

    for (let index = 0; index < 8; index += 1) {
      logger.info("tick.step", "Processed game tick.", { index });
    }
    logger.close();

    expect(existsSync(path.join(dir, "server.ndjson"))).toBe(true);
    expect(existsSync(path.join(dir, "server.1.ndjson"))).toBe(true);
    expect(existsSync(path.join(dir, "server.2.ndjson"))).toBe(true);
    expect(existsSync(path.join(dir, "server.3.ndjson"))).toBe(false);

    const activeLines = readFileSync(path.join(dir, "server.ndjson"), "utf8").trim().split("\n");
    const parsed: unknown = JSON.parse(activeLines[0] ?? "{}");
    expect(parsed).toMatchObject({ schema: 1, service: "server" });
  });

  it("emits standardized service lifecycle and error records", () => {
    const sink = new MemorySink();
    const logger = new Logger("server", "lifecycle", "info", {}, [sink]);
    const lifecycle = new ServiceLifecycle(logger, { port: 43594 });
    lifecycle.markStarted();
    lifecycle.markFailed(new Error("boom"));
    lifecycle.stop("shutdown");

    const events = sink.records.map((entry) => entry.event);
    expect(events).toEqual([
      "service.starting",
      "service.started",
      "service.failed",
      "service.stopping",
      "service.stopped",
    ]);
    expect(sink.records[2]?.error?.message).toBe("boom");
  });

  it("parses OPEN592_LOG_* environment variables", () => {
    const dir = createTempDir();
    const config = loadLogConfigFromEnv("server", {
      OPEN592_LOG_DIR: dir,
      OPEN592_LOG_LEVEL: "debug",
      OPEN592_LOG_OVERRIDES: "engine.tick=trace,js5=warn",
      OPEN592_LOG_CONSOLE: "off",
      OPEN592_LOG_MAX_BYTES: "4096",
      OPEN592_LOG_MAX_FILES: "3",
    });

    const logger = createLogger(config);
    logger.info("service.probe", "Probe written.");
    logger.close();

    expect(config.level).toBe("debug");
    expect(config.overrides).toEqual({ "engine.tick": "trace", js5: "warn" });
    expect(existsSync(path.join(dir, "server.ndjson"))).toBe(true);
  });
});
