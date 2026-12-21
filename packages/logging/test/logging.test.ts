import { spawnSync } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, rmSync, unlinkSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";

import { afterEach, describe, expect, it } from "vitest";

import {
  computeBuildInfo,
  createLogger,
  formatBuildTag,
  loadBakedBuildInfo,
  loadLogConfigFromEnv,
  LOG_SCHEMA_VERSION,
  Logger,
  MemorySink,
  RotatingFileSink,
  ServiceLifecycle,
} from "../src/index.ts";
import type { BuildInfo } from "../src/index.ts";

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

  it("embeds build version, commit, dirty flag, and dirty_hash into every log record", () => {
    const sink = new MemorySink();
    const cleanBuild: BuildInfo = {
      version: "0.0.1",
      commit: "0123456789abcdef0123456789abcdef01234567",
      dirty: false,
    };
    const dirtyBuild: BuildInfo = {
      version: "0.0.1",
      commit: "0123456789abcdef0123456789abcdef01234567",
      dirty: true,
      dirty_hash: "a".repeat(64),
    };

    const cleanLogger = new Logger(
      "server",
      "engine",
      "info",
      {},
      [sink],
      {},
      100,
      "host-a",
      cleanBuild,
    );
    const dirtyLogger = new Logger(
      "server",
      "engine",
      "info",
      {},
      [sink],
      {},
      100,
      "host-a",
      dirtyBuild,
    );

    cleanLogger.info("build.clean", "Clean build record.");
    dirtyLogger.child("sub").info("build.dirty", "Dirty build record.");

    expect(sink.records[0]?.build).toEqual(cleanBuild);
    expect(sink.lines[0]).not.toContain("dirty_hash");
    expect(sink.records[1]?.build).toEqual(dirtyBuild);
    expect(sink.lines[1]).toContain(`"dirty_hash":"${"a".repeat(64)}"`);
    expect(formatBuildTag(cleanBuild)).toBe("0.0.1+0123456789ab");
    expect(formatBuildTag(dirtyBuild)).toBe("0.0.1+0123456789ab.dirty.aaaaaaaaaaaa");
  });

  it("computes deterministic dirty checkout hashes across unstaged, staged, untracked, deleted, and renamed files", () => {
    const repo = createTempDir();
    const git = (args: readonly string[]): void => {
      const result = spawnSync("git", args, {
        cwd: repo,
        encoding: "utf8",
        shell: false,
        env: {
          ...process.env,
          GIT_AUTHOR_NAME: "Test",
          GIT_AUTHOR_EMAIL: "test@example.com",
          GIT_COMMITTER_NAME: "Test",
          GIT_COMMITTER_EMAIL: "test@example.com",
        },
      });
      if (result.status !== 0) {
        throw new Error(`git ${args.join(" ")} failed: ${result.stderr}`);
      }
    };

    git(["init"]);
    git(["config", "commit.gpgsign", "false"]);
    writeFileSync(path.join(repo, "VERSION"), "0.0.1\n", "utf8");
    writeFileSync(path.join(repo, "tracked.txt"), "initial\n", "utf8");
    writeFileSync(path.join(repo, "rename-me.txt"), "movable\n", "utf8");
    git(["add", "VERSION", "tracked.txt", "rename-me.txt"]);
    git(["commit", "-m", "Initial commit"]);

    const clean = computeBuildInfo(repo);
    expect(clean.version).toBe("0.0.1");
    expect(clean.commit).toMatch(/^[0-9a-f]{40}$/u);
    expect(clean.dirty).toBe(false);
    expect(clean.dirty_hash).toBeUndefined();

    writeFileSync(path.join(repo, "tracked.txt"), "unstaged-edit\n", "utf8");
    const unstaged = computeBuildInfo(repo);
    expect(unstaged.dirty).toBe(true);
    expect(unstaged.dirty_hash).toMatch(/^[0-9a-f]{64}$/u);
    expect(computeBuildInfo(repo).dirty_hash).toBe(unstaged.dirty_hash);

    git(["add", "tracked.txt"]);
    const staged = computeBuildInfo(repo);
    expect(staged.dirty).toBe(true);
    expect(staged.dirty_hash).not.toBe(unstaged.dirty_hash);

    writeFileSync(path.join(repo, "untracked.bin"), Buffer.from([0x00, 0x01, 0xff, 0x42]));
    const withUntracked = computeBuildInfo(repo);
    expect(withUntracked.dirty_hash).not.toBe(staged.dirty_hash);

    git(["mv", "rename-me.txt", "renamed.txt"]);
    const withRename = computeBuildInfo(repo);
    expect(withRename.dirty_hash).not.toBe(withUntracked.dirty_hash);

    unlinkSync(path.join(repo, "untracked.bin"));
    git(["reset", "--hard", "HEAD"]);
    const backToClean = computeBuildInfo(repo);
    expect(backToClean.dirty).toBe(false);
    expect(backToClean.dirty_hash).toBeUndefined();

    const bakedPath = path.join(repo, "build-info.json");
    writeFileSync(bakedPath, JSON.stringify(withRename), "utf8");
    expect(loadBakedBuildInfo(bakedPath)).toEqual(withRename);
  });
});
