---
title: Structured Logging
description: Unified cross-language NDJSON logging architecture across TypeScript, Java 27, and C++23 with rotating file sinks and ClickHouse/Grafana readiness.
---

## Architecture

Every Open592 service—TypeScript server and scripts, Java 27 client pipeline and runtime, C++23 native libraries, and future client diagnostic harnesses—emits structured UTF-8 **NDJSON (JSON Lines)** records conforming to a single `v1` schema (`tools/logging/schema.json`) into a shared log directory.

```mermaid
flowchart LR
  TS["TypeScript (@open592/logging)"] --> F["Rotating NDJSON files (logs/<service>.ndjson)"]
  JV["Java 27 (:runtime:logging)"] --> F
  CPP["C++23 (open592::logging)"] --> F
  F --> DEV["Local dev console & file inspection"]
  F -. "future collector (Vector / OTel)" .-> CH["ClickHouse"]
  CH -.-> GF["Grafana Dashboards & Alerts"]
```

## Canonical NDJSON Record (`schema: 1`)

Each line is one self-contained JSON object terminated by `\n`:

```json
{
  "schema": 1,
  "ts": "2026-12-21T09:15:00.123456Z",
  "level": "info",
  "severity": 9,
  "service": "server",
  "component": "engine.lifecycle",
  "event": "service.started",
  "msg": "Server initialized.",
  "pid": 14820,
  "host": "dev-win11",
  "build": {
    "version": "0.0.1",
    "commit": "74e1214a3c9e0b1234567890abcdef1234567890",
    "dirty": true,
    "dirty_hash": "9f3c2a1b4e8d7c6b5a4938271605f4e3d2c1b0a9f8e7d6c5b4a39281706f5e4d"
  },
  "trace_id": "a1b2c3d4e5f60718",
  "session_id": "sess-0001",
  "tick": 0,
  "fields": {
    "port": 43594,
    "tick_ms": 600
  }
}
```

| Field                              | Type            | Purpose                                                                                                                                                |
| ---------------------------------- | --------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `schema`                           | `1`             | Fixed schema version for safe evolution                                                                                                                |
| `ts`                               | RFC 3339 UTC    | Timestamp (`DateTime64(6, 'UTC')` in ClickHouse)                                                                                                       |
| `level` / `severity`               | string / int    | OpenTelemetry severity mapping: `trace` (`1`), `debug` (`5`), `info` (`9`), `warn` (`13`), `error` (`17`), `fatal` (`21`)                              |
| `service`                          | string          | Low-cardinality process identifier (`server`, `server-live`, `coordinator`, `world-<id>`, `client`, `client-pipeline`, `natives.jaggl`, `diagnostics`) |
| `component`                        | string          | Dotted subsystem hierarchy (`engine.tick`, `engine.login`, `js5.cache`, `jaggl.context`)                                                               |
| `event`                            | string          | Stable low-cardinality machine event key for grouping and alerting                                                                                     |
| `msg`                              | string          | Concise human-readable summary                                                                                                                         |
| `pid` / `host`                     | int / string    | Process ID and hostname for multi-process or clustered deployments                                                                                     |
| `build`                            | object          | Build identity (`version`, `commit`, `dirty`, and `dirty_hash` when `dirty` is `true`)                                                                 |
| `trace_id` / `session_id` / `tick` | optional        | Top-level correlation columns for tracing across 2,000+ concurrent clients and 600ms ticks                                                             |
| `fields`                           | optional object | Flat primitive event attributes (`string`, `number`, `boolean`, `null`)                                                                                |
| `error`                            | optional object | Structured failure detail (`type`, `message`, optional `code`, optional `stack`)                                                                       |

## Project Version & Build Identity

Every log record embeds a `build` object tying logs from TypeScript, Java 27, and C++23 binaries back to the exact source snapshot that produced them:

- **`build.version`:** Semantic project version sourced from the root `VERSION` file (starting at `0.0.1`), synchronized across `package.json`, Gradle (`client/build.gradle.kts`), and CMake (`natives/CMakeLists.txt`), and enforced by `just lint`.
- **`build.commit`:** Full 40-character lowercase git `HEAD` commit SHA (`"unknown"` outside a git checkout).
- **`build.dirty`:** `true` when the build checkout contains any staged, unstaged, or non-ignored untracked changes; `false` on a clean tree.
- **`build.dirty_hash`:** Omitted when `dirty` is `false`. When `dirty` is `true`, a deterministic 64-character lowercase SHA-256 digest of the canonical `open592-dirty-v1` manifest:

```text
open592-dirty-v1
commit <head_sha>
<XY> <path>[ <- <orig_path>] index=<mode:oid:stage|-> worktree=<file_sha256|missing|dir>
```

Entries are derived from `git -c core.quotepath=false status --porcelain=v1 --untracked-files=all` (plus `git ls-files --stage` when any path is staged), sorted strictly by UTF-8 code-unit order on `(path, XY, orig_path)`, and hashed without mutating `.git/index` or `.git/objects`.

A single canonical implementation in `packages/logging/src/build-info.ts` (exposed via `scripts/build-info.ts`) feeds all three toolchains so cross-language hash drift is impossible:

- **TypeScript (`@open592/logging`):** Reads a baked `dist/build-info.json` (`scripts/build-info.ts --format json`) when running compiled output (`just build`), or computes live once at startup when executing directly from `src/` (`just server`).
- **Java 27 (`:runtime:logging`):** Gradle's `generateBuildInfo` task invokes `node scripts/build-info.ts --format properties` to embed `META-INF/open592/build-info.properties` into the JAR, cached in `BuildInfo.current()`.
- **C++23 (`open592::logging`):** CMake's `open592_generate_build_info` target invokes `node scripts/build-info.ts --format cpp` at build time (rewriting only on change) and compiles `open592::logging::current_build_info()`.

Helper APIs (`formatBuildTag`, `BuildInfo.displayTag()`, `open592::logging::format_build_tag`) also format compact SemVer 2.0.0 tags such as `0.0.1+74e1214a9b2c` or `0.0.1+74e1214a9b2c.dirty.9f3c2a1b4e8d`.

## Environment Configuration

All three libraries read the same environment variables:

| Variable                | Default    | Description                                                                            |
| ----------------------- | ---------- | -------------------------------------------------------------------------------------- |
| `OPEN592_LOG_DIR`       | `./logs`   | Central directory receiving `<service>.ndjson` files                                   |
| `OPEN592_LOG_LEVEL`     | `info`     | Global minimum severity (`trace`, `debug`, `info`, `warn`, `error`, `fatal`)           |
| `OPEN592_LOG_OVERRIDES` | _(empty)_  | Comma-separated prefix overrides, e.g. `engine.tick=trace,jaggl=debug,js5=warn`        |
| `OPEN592_LOG_CONSOLE`   | `pretty`   | Console sink format: `pretty`, `json`, or `off`                                        |
| `OPEN592_LOG_MAX_BYTES` | `10485760` | Maximum active file size in bytes before rotation (10 MiB)                             |
| `OPEN592_LOG_MAX_FILES` | `5`        | Number of rotated backups retained (`<service>.1.ndjson` through `<service>.5.ndjson`) |

### Prefix-Based Granular Overrides

Component override matching selects the **longest matching dot-delimited prefix** (for example, `engine.login=trace` overrides `engine=debug`, which overrides `OPEN592_LOG_LEVEL=info`). Disabled log calls short-circuit before serializing fields so hot loops (600ms server ticks and GPU render loops) incur negligible overhead.

## Standard Lifecycle Events

Every service uses its language's `ServiceLifecycle` helper to emit uniform lifecycle events:

- `service.starting` — emitted at boot with runtime metadata and effective log configuration.
- `service.started` — emitted once ready with `duration_ms`.
- `service.stopping` — emitted on signal or clean shutdown request with `reason`.
- `service.stopped` — emitted immediately before flushing and closing sinks with `uptime_ms`.
- `service.failed` — emitted with structured `error` details and synchronously flushed before exit.
- `error.unhandled` — reserved for global uncaught exception hooks.

## Rotating File Sink Contract

Active logs write to `<logDir>/<service>.ndjson`. When appending a record would exceed `maxBytes`, the sink flushes and closes the active handle before rotating `<service>.(N-1).ndjson` → `<service>.N.ndjson` and `<service>.ndjson` → `<service>.1.ndjson`, then opens a fresh `<service>.ndjson`. Closing before renaming guarantees identical rotation semantics on Windows 11, Ubuntu Linux, and macOS.

## ClickHouse Ingestion Layout (Future)

Because every record is flat NDJSON with top-level low-cardinality keys, a collector such as Vector or OpenTelemetry Collector can tail `<logDir>/*.ndjson` directly into ClickHouse:

```sql
CREATE TABLE open592_logs (
    schema      UInt8,
    ts          DateTime64(6, 'UTC'),
    level       LowCardinality(String),
    severity    UInt8,
    service     LowCardinality(String),
    component   LowCardinality(String),
    event       LowCardinality(String),
    msg         String,
    pid         UInt32,
    host        LowCardinality(String),
    build_version    LowCardinality(String),
    build_commit     LowCardinality(String),
    build_dirty      Bool,
    build_dirty_hash LowCardinality(String) DEFAULT '',
    trace_id    String DEFAULT '',
    session_id  String DEFAULT '',
    tick        Nullable(UInt64),
    fields      String DEFAULT '{}',
    error_type  LowCardinality(String) DEFAULT '',
    error_msg   String DEFAULT '',
    error_stack String DEFAULT ''
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(ts)
ORDER BY (service, component, severity, ts);
```
