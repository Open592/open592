#pragma once

#include <chrono>
#include <cstddef>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <variant>
#include <vector>

namespace open592::logging {

/** Canonical schema version number for Open592 structured log records. */
inline constexpr std::uint32_t kSchemaVersion = 1U;

/** Default active log file size threshold in bytes (10 MiB). */
inline constexpr std::uint64_t kDefaultMaxBytes = 10ULL * 1024ULL * 1024ULL;

/** Default number of rotated backup files retained. */
inline constexpr std::uint32_t kDefaultMaxFiles = 5U;

/** Supported log severity levels carrying OpenTelemetry numeric values. */
enum class LogLevel : std::uint8_t {
    /** Ultra-granular diagnostic events. */
    Trace = 1,
    /** Detailed developer diagnostics. */
    Debug = 5,
    /** Operational and lifecycle milestones. */
    Info = 9,
    /** Recoverable anomalies and fallbacks. */
    Warn = 13,
    /** Subsystem or call failures. */
    Error = 17,
    /** Unrecoverable process failures. */
    Fatal = 21,
};

/** Console sink output format. */
enum class ConsoleLogMode : std::uint8_t {
    /** Human-readable single-line stderr output. */
    Pretty,
    /** Raw NDJSON lines written to stderr. */
    Json,
    /** Disables console output entirely. */
    Off,
};

/** Primitive attribute value permitted inside structured log record fields. */
using FieldValue = std::variant<std::string, std::int64_t, double, bool, std::nullptr_t>;

/** Named primitive attribute entry serialized into the {@code fields} JSON object. */
struct Field {
    /** Attribute key name. */
    std::string key;
    /** Primitive attribute value. */
    FieldValue value;
};

/** Structured error payload serialized inside a {@link LogRecord}. */
struct LogError {
    /** Error class or domain error identifier. */
    std::string type;
    /** Human-readable error message. */
    std::string message;
    /** Optional machine-readable error code. */
    std::optional<std::string> code;
    /** Optional formatted stack trace. */
    std::optional<std::string> stack;
};

/** Optional cross-service correlation identifiers attached to emitted log records. */
struct LogContext {
    /** Distributed trace identifier. */
    std::optional<std::string> trace_id;
    /** Session or connection identifier. */
    std::optional<std::string> session_id;
    /** Monotonic server tick or client frame index. */
    std::optional<std::uint64_t> tick;
};

/** Build and source-checkout identity embedded in every structured {@link LogRecord}. */
struct BuildInfo {
    /** Semantic project version loaded from the repository {@code VERSION} file. */
    std::string version;
    /** Full git HEAD commit hash, or {@code "unknown"} outside a git checkout. */
    std::string commit;
    /** Whether the build checkout had staged, unstaged, or untracked changes. */
    bool dirty = false;
    /** Canonical SHA-256 content hash of the dirty checkout manifest, present only when dirty. */
    std::optional<std::string> dirty_hash;
};

/** Canonical v1 structured log record emitted by native modules. */
struct LogRecord {
    /** Fixed schema version identifier (1). */
    std::uint32_t schema = kSchemaVersion;
    /** UTC timestamp of the event. */
    std::chrono::system_clock::time_point timestamp;
    /** Severity level. */
    LogLevel level = LogLevel::Info;
    /** Low-cardinality service identifier. */
    std::string service;
    /** Dotted subsystem identifier. */
    std::string component;
    /** Low-cardinality dotted machine event key. */
    std::string event;
    /** Concise human-readable summary message. */
    std::string message;
    /** Operating system process identifier. */
    std::uint32_t pid = 0U;
    /** Hostname where the process is executing. */
    std::string host;
    /** Build version, git commit, and dirty-checkout identity. */
    BuildInfo build;
    /** Optional correlation identifiers. */
    LogContext context;
    /** Optional flat event attributes. */
    std::vector<Field> fields;
    /** Optional structured failure detail. */
    std::optional<LogError> error;
};

/** Runtime configuration controlling sinks, rotation, and per-component levels. */
struct LogConfig {
    /** Service identifier written into records and active filename. */
    std::string service;
    /** Global default minimum log level. */
    LogLevel level = LogLevel::Info;
    /** Prefix-based per-component log level overrides. */
    std::map<std::string, LogLevel> overrides;
    /** Optional directory receiving rotating NDJSON files. */
    std::optional<std::filesystem::path> log_dir;
    /** Maximum active file size in bytes before rotation. */
    std::uint64_t max_bytes = kDefaultMaxBytes;
    /** Maximum rotated backup files retained. */
    std::uint32_t max_files = kDefaultMaxFiles;
    /** Console output rendering mode. */
    ConsoleLogMode console_mode = ConsoleLogMode::Pretty;
    /** Optional explicit build identity override; defaults to {@link current_build_info}. */
    std::optional<BuildInfo> build;
};

/** Returns the compile-time build identity embedded into this native library. */
[[nodiscard]] const BuildInfo& current_build_info() noexcept;

/** Formats a compact SemVer 2.0.0 build tag such as {@code 0.0.1+74e1214a9b2c}. */
[[nodiscard]] std::string format_build_tag(const BuildInfo& build);

/** Returns the lowercase wire label for {@code level}. */
[[nodiscard]] std::string_view level_label(LogLevel level) noexcept;

/** Parses a case-insensitive log level string. */
[[nodiscard]] std::optional<LogLevel> parse_log_level(std::string_view raw) noexcept;

/** Resolves the effective minimum log level for a dotted component using longest-prefix matching.
 */
[[nodiscard]] LogLevel
resolve_effective_level(std::string_view component, LogLevel default_level,
                        const std::map<std::string, LogLevel>& overrides) noexcept;

/** Loads structured logging configuration from standard {@code OPEN592_LOG_*} environment
 * variables. */
[[nodiscard]] LogConfig load_config_from_env(std::string service);

/** Encodes a {@link LogRecord} into a single compact RFC 8259 JSON line without a trailing newline.
 */
[[nodiscard]] std::string encode_json_line(const LogRecord& record);

/** Abstract output destination receiving structured log records. */
class LogSink {
  public:
    /** Virtual destructor for polymorphic sink lifetimes. */
    virtual ~LogSink() = default;

    /** Writes a single structured log record and its pre-encoded JSON line. */
    virtual void write(const LogRecord& record, std::string_view json_line) = 0;

    /** Flushes buffered records to durable storage. */
    virtual void flush() = 0;

    /** Flushes and releases resources held by the sink. */
    virtual void close() = 0;
};

/** Thread-safe, size-based rotating NDJSON file sink safe on Windows, Linux, and macOS. */
class RotatingFileSink final : public LogSink {
  public:
    /** Opens or creates the active NDJSON log file in {@code log_dir}. */
    RotatingFileSink(std::filesystem::path log_dir, std::string_view service,
                     std::uint64_t max_bytes, std::uint32_t max_files);

    /** Flushes and closes the active file on destruction. */
    ~RotatingFileSink() override;

    /** Returns the filesystem path of the active NDJSON file. */
    [[nodiscard]] const std::filesystem::path& active_path() const noexcept;

    /** Writes a JSON line and rotates files when {@code max_bytes} would be exceeded. */
    void write(const LogRecord& record, std::string_view json_line) override;

    /** Flushes the active file stream. */
    void flush() override;

    /** Flushes and closes the active file stream. */
    void close() override;

  private:
    void open_active_file();
    void close_active_file();
    [[nodiscard]] std::filesystem::path rotated_path(std::uint32_t index) const;
    void rotate();

    std::filesystem::path active_path_;
    std::uint64_t max_bytes_;
    std::uint32_t max_files_;
    std::mutex mutex_;
    std::ofstream stream_;
    std::uint64_t current_size_ = 0U;
};

/** Thread-safe console sink writing pretty lines or raw NDJSON to standard error. */
class ConsoleSink final : public LogSink {
  public:
    /** Constructs a console sink using the specified rendering mode. */
    explicit ConsoleSink(ConsoleLogMode mode) noexcept;

    /** Writes a formatted log record to standard error. */
    void write(const LogRecord& record, std::string_view json_line) override;

    /** Flushes standard error. */
    void flush() override;

    /** Flushes standard error prior to shutdown. */
    void close() override;

  private:
    ConsoleLogMode mode_;
    std::mutex mutex_;
};

/** Thread-safe in-memory sink capturing structured records for unit tests. */
class MemorySink final : public LogSink {
  public:
    /** Returns a copy of all captured {@link LogRecord} entries. */
    [[nodiscard]] std::vector<LogRecord> records() const;

    /** Returns a copy of all captured raw NDJSON lines. */
    [[nodiscard]] std::vector<std::string> lines() const;

    /** Appends a record and raw JSON line into memory. */
    void write(const LogRecord& record, std::string_view json_line) override;

    /** No-op flush for in-memory storage. */
    void flush() override;

    /** No-op close for in-memory storage. */
    void close() override;

  private:
    mutable std::mutex mutex_;
    std::vector<LogRecord> records_;
    std::vector<std::string> lines_;
};

/** Structured logger emitting canonical v1 NDJSON records across native libraries. */
class Logger final {
  public:
    /** Constructs a logger bound to a configuration, component, sinks, and optional correlation
     * context. */
    Logger(LogConfig config, std::string component, std::vector<std::shared_ptr<LogSink>> sinks,
           LogContext context = {});

    /** Creates a root logger configured with rotating file and optional console sinks. */
    [[nodiscard]] static Logger create(const LogConfig& config,
                                       std::string component = "lifecycle");

    /** Returns whether {@code level} passes this logger's active severity threshold. */
    [[nodiscard]] bool is_enabled(LogLevel level) const noexcept;

    /** Creates a child logger scoped to a dotted sub-component with merged correlation context. */
    [[nodiscard]] Logger child(std::string_view sub_component, LogContext extra_context = {}) const;

    /** Creates a sibling logger on the same component with merged correlation context. */
    [[nodiscard]] Logger with_context(LogContext extra_context) const;

    /** Emits a structured log record when {@code level} is enabled. */
    void log(LogLevel level, std::string_view event, std::string_view message,
             std::vector<Field> fields = {}, std::optional<LogError> error = std::nullopt) const;

    /** Emits a trace-level diagnostic event. */
    void trace(std::string_view event, std::string_view message,
               std::vector<Field> fields = {}) const;

    /** Emits a debug-level diagnostic event. */
    void debug(std::string_view event, std::string_view message,
               std::vector<Field> fields = {}) const;

    /** Emits an informational operational or lifecycle event. */
    void info(std::string_view event, std::string_view message,
              std::vector<Field> fields = {}) const;

    /** Emits a warning event for recoverable anomalies. */
    void warn(std::string_view event, std::string_view message, std::vector<Field> fields = {},
              std::optional<LogError> error = std::nullopt) const;

    /** Emits an error event carrying structured failure detail. */
    void error(std::string_view event, std::string_view message,
               std::optional<LogError> error = std::nullopt, std::vector<Field> fields = {}) const;

    /** Emits a fatal error event indicating unrecoverable process failure. */
    void fatal(std::string_view event, std::string_view message,
               std::optional<LogError> error = std::nullopt, std::vector<Field> fields = {}) const;

    /** Flushes all attached sinks. */
    void flush() const;

    /** Flushes and closes all attached sinks. */
    void close() const;

  private:
    Logger(LogConfig config, std::string component, std::vector<std::shared_ptr<LogSink>> sinks,
           LogContext context, std::uint32_t pid, std::string host, BuildInfo build);

    LogConfig config_;
    std::string component_;
    LogLevel effective_level_;
    std::vector<std::shared_ptr<LogSink>> sinks_;
    LogContext context_;
    std::uint32_t pid_;
    std::string host_;
    BuildInfo build_;
};

/** Standardized lifecycle helper emitting startup, uptime, failure, and shutdown events. */
class ServiceLifecycle final {
  public:
    /** Begins tracking startup and emits {@code service.starting}. */
    explicit ServiceLifecycle(const Logger& logger, std::vector<Field> metadata = {});

    /** Marks startup complete and emits {@code service.started} with {@code duration_ms}. */
    void mark_started(std::vector<Field> metadata = {});

    /** Emits {@code service.failed} with structured error detail and flushes all sinks. */
    void mark_failed(LogError error, std::vector<Field> metadata = {}) const;

    /** Emits {@code service.stopping} and {@code service.stopped}, then closes all sinks. */
    void stop(std::string_view reason, std::vector<Field> metadata = {}) const;

  private:
    const Logger& logger_;
    std::chrono::steady_clock::time_point start_time_;
    std::optional<std::chrono::steady_clock::time_point> started_time_;
};

}
