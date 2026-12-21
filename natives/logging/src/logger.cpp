#include "open592/logging/logger.hpp"

#include "platform_host.hpp"

#include <algorithm>
#include <cctype>
#include <charconv>

namespace open592::logging {

namespace {

std::string trim_ascii(std::string_view input) {
    std::size_t start = 0U;
    while (start < input.size() && std::isspace(static_cast<unsigned char>(input[start])) != 0) {
        ++start;
    }
    std::size_t end = input.size();
    while (end > start && std::isspace(static_cast<unsigned char>(input[end - 1U])) != 0) {
        --end;
    }
    return std::string(input.substr(start, end - start));
}

std::string to_lower_ascii(std::string_view input) {
    std::string result(input);
    std::transform(result.begin(), result.end(), result.begin(),
                   [](unsigned char ch) { return static_cast<char>(std::tolower(ch)); });
    return result;
}

std::map<std::string, LogLevel> parse_overrides(std::string_view raw) {
    std::map<std::string, LogLevel> overrides;
    std::size_t pos = 0U;
    while (pos <= raw.size()) {
        const std::size_t comma = raw.find(',', pos);
        const std::string_view token =
            comma == std::string_view::npos ? raw.substr(pos) : raw.substr(pos, comma - pos);
        const std::size_t eq = token.find('=');
        if (eq != std::string_view::npos && eq > 0U) {
            const std::string prefix = trim_ascii(token.substr(0U, eq));
            const auto parsed = parse_log_level(token.substr(eq + 1U));
            if (!prefix.empty() && parsed.has_value()) {
                overrides.insert_or_assign(prefix, *parsed);
            }
        }
        if (comma == std::string_view::npos) {
            break;
        }
        pos = comma + 1U;
    }
    return overrides;
}

std::uint64_t parse_u64_or(const std::optional<std::string>& raw, std::uint64_t fallback) {
    if (!raw.has_value()) {
        return fallback;
    }
    const std::string trimmed = trim_ascii(*raw);
    std::uint64_t value = 0U;
    const auto [ptr, ec] = std::from_chars(trimmed.data(), trimmed.data() + trimmed.size(), value);
    if (ec != std::errc{} || ptr != trimmed.data() + trimmed.size()) {
        return fallback;
    }
    return value;
}

LogContext merge_context(const LogContext& base, const LogContext& overlay) {
    return LogContext{
        .trace_id = overlay.trace_id.has_value() ? overlay.trace_id : base.trace_id,
        .session_id = overlay.session_id.has_value() ? overlay.session_id : base.session_id,
        .tick = overlay.tick.has_value() ? overlay.tick : base.tick,
    };
}

}

std::string_view level_label(LogLevel level) noexcept {
    switch (level) {
    case LogLevel::Trace:
        return "trace";
    case LogLevel::Debug:
        return "debug";
    case LogLevel::Info:
        return "info";
    case LogLevel::Warn:
        return "warn";
    case LogLevel::Error:
        return "error";
    case LogLevel::Fatal:
        return "fatal";
    }
    return "info";
}

std::optional<LogLevel> parse_log_level(std::string_view raw) noexcept {
    const std::string normalized = to_lower_ascii(trim_ascii(raw));
    if (normalized == "trace") {
        return LogLevel::Trace;
    }
    if (normalized == "debug") {
        return LogLevel::Debug;
    }
    if (normalized == "info") {
        return LogLevel::Info;
    }
    if (normalized == "warn") {
        return LogLevel::Warn;
    }
    if (normalized == "error") {
        return LogLevel::Error;
    }
    if (normalized == "fatal") {
        return LogLevel::Fatal;
    }
    return std::nullopt;
}

LogLevel resolve_effective_level(std::string_view component, LogLevel default_level,
                                 const std::map<std::string, LogLevel>& overrides) noexcept {
    std::optional<LogLevel> matched;
    std::size_t matched_length = 0U;
    for (const auto& [prefix, level] : overrides) {
        const bool exact = component == prefix;
        const bool child = component.size() > prefix.size() && component.starts_with(prefix) &&
                           component[prefix.size()] == '.';
        if ((exact || child) && (!matched.has_value() || prefix.size() > matched_length)) {
            matched = level;
            matched_length = prefix.size();
        }
    }
    return matched.value_or(default_level);
}

LogConfig load_config_from_env(std::string service) {
    LogConfig config;
    config.service = std::move(service);

    if (const auto raw_level = platform::read_env("OPEN592_LOG_LEVEL"); raw_level.has_value()) {
        if (const auto parsed = parse_log_level(*raw_level); parsed.has_value()) {
            config.level = *parsed;
        }
    }

    if (const auto raw_overrides = platform::read_env("OPEN592_LOG_OVERRIDES");
        raw_overrides.has_value()) {
        config.overrides = parse_overrides(*raw_overrides);
    }

    if (const auto raw_dir = platform::read_env("OPEN592_LOG_DIR");
        raw_dir.has_value() && !trim_ascii(*raw_dir).empty()) {
        config.log_dir = std::filesystem::path(trim_ascii(*raw_dir));
    } else {
        config.log_dir = std::filesystem::path("logs");
    }

    const std::uint64_t parsed_bytes =
        parse_u64_or(platform::read_env("OPEN592_LOG_MAX_BYTES"), kDefaultMaxBytes);
    config.max_bytes = parsed_bytes > 0U ? parsed_bytes : kDefaultMaxBytes;
    config.max_files = static_cast<std::uint32_t>(
        parse_u64_or(platform::read_env("OPEN592_LOG_MAX_FILES"), kDefaultMaxFiles));

    if (const auto raw_console = platform::read_env("OPEN592_LOG_CONSOLE");
        raw_console.has_value()) {
        const std::string normalized = to_lower_ascii(trim_ascii(*raw_console));
        if (normalized == "json") {
            config.console_mode = ConsoleLogMode::Json;
        } else if (normalized == "off") {
            config.console_mode = ConsoleLogMode::Off;
        } else {
            config.console_mode = ConsoleLogMode::Pretty;
        }
    }

    return config;
}

std::string format_build_tag(const BuildInfo& build) {
    constexpr std::size_t kShortHashLength = 12U;
    const std::string_view short_commit =
        build.commit == "unknown" ? std::string_view("unknown")
                                  : std::string_view(build.commit).substr(0U, kShortHashLength);
    if (build.dirty && build.dirty_hash.has_value()) {
        const std::string_view short_dirty =
            std::string_view(*build.dirty_hash).substr(0U, kShortHashLength);
        return build.version + "+" + std::string(short_commit) + ".dirty." +
               std::string(short_dirty);
    }
    return build.version + "+" + std::string(short_commit);
}

Logger::Logger(LogConfig config, std::string component, std::vector<std::shared_ptr<LogSink>> sinks,
               LogContext context)
    : Logger(config, std::move(component), std::move(sinks), std::move(context),
             platform::current_process_id(), platform::current_hostname(),
             config.build.value_or(current_build_info())) {
}

Logger::Logger(LogConfig config, std::string component, std::vector<std::shared_ptr<LogSink>> sinks,
               LogContext context, std::uint32_t pid, std::string host, BuildInfo build)
    : config_(std::move(config)), component_(std::move(component)),
      effective_level_(resolve_effective_level(component_, config_.level, config_.overrides)),
      sinks_(std::move(sinks)), context_(std::move(context)), pid_(pid), host_(std::move(host)),
      build_(std::move(build)) {
}

Logger Logger::create(const LogConfig& config, std::string component) {
    std::vector<std::shared_ptr<LogSink>> sinks;
    if (config.log_dir.has_value()) {
        sinks.push_back(std::make_shared<RotatingFileSink>(*config.log_dir, config.service,
                                                           config.max_bytes, config.max_files));
    }
    if (config.console_mode != ConsoleLogMode::Off) {
        sinks.push_back(std::make_shared<ConsoleSink>(config.console_mode));
    }
    return Logger(config, std::move(component), std::move(sinks));
}

bool Logger::is_enabled(LogLevel level) const noexcept {
    return static_cast<std::uint8_t>(level) >= static_cast<std::uint8_t>(effective_level_);
}

Logger Logger::child(std::string_view sub_component, LogContext extra_context) const {
    const std::string next_component = component_.empty()
                                           ? std::string(sub_component)
                                           : component_ + "." + std::string(sub_component);
    return Logger(config_, next_component, sinks_, merge_context(context_, extra_context), pid_,
                  host_, build_);
}

Logger Logger::with_context(LogContext extra_context) const {
    return Logger(config_, component_, sinks_, merge_context(context_, extra_context), pid_, host_,
                  build_);
}

void Logger::log(LogLevel level, std::string_view event, std::string_view message,
                 std::vector<Field> fields, std::optional<LogError> error) const {
    if (!is_enabled(level)) {
        return;
    }

    LogRecord record{
        .schema = kSchemaVersion,
        .timestamp = std::chrono::system_clock::now(),
        .level = level,
        .service = config_.service,
        .component = component_,
        .event = std::string(event),
        .message = std::string(message),
        .pid = pid_,
        .host = host_,
        .build = build_,
        .context = context_,
        .fields = std::move(fields),
        .error = std::move(error),
    };

    const std::string json_line = encode_json_line(record);
    for (const auto& sink : sinks_) {
        sink->write(record, json_line);
    }
}

void Logger::trace(std::string_view event, std::string_view message,
                   std::vector<Field> fields) const {
    log(LogLevel::Trace, event, message, std::move(fields));
}

void Logger::debug(std::string_view event, std::string_view message,
                   std::vector<Field> fields) const {
    log(LogLevel::Debug, event, message, std::move(fields));
}

void Logger::info(std::string_view event, std::string_view message,
                  std::vector<Field> fields) const {
    log(LogLevel::Info, event, message, std::move(fields));
}

void Logger::warn(std::string_view event, std::string_view message, std::vector<Field> fields,
                  std::optional<LogError> error) const {
    log(LogLevel::Warn, event, message, std::move(fields), std::move(error));
}

void Logger::error(std::string_view event, std::string_view message, std::optional<LogError> error,
                   std::vector<Field> fields) const {
    log(LogLevel::Error, event, message, std::move(fields), std::move(error));
}

void Logger::fatal(std::string_view event, std::string_view message, std::optional<LogError> error,
                   std::vector<Field> fields) const {
    log(LogLevel::Fatal, event, message, std::move(fields), std::move(error));
}

void Logger::flush() const {
    for (const auto& sink : sinks_) {
        sink->flush();
    }
}

void Logger::close() const {
    for (const auto& sink : sinks_) {
        sink->close();
    }
}

ServiceLifecycle::ServiceLifecycle(const Logger& logger, std::vector<Field> metadata)
    : logger_(logger), start_time_(std::chrono::steady_clock::now()) {
    logger_.info("service.starting", "Service starting.", std::move(metadata));
}

void ServiceLifecycle::mark_started(std::vector<Field> metadata) {
    started_time_ = std::chrono::steady_clock::now();
    const double duration_ms =
        std::chrono::duration<double, std::milli>(*started_time_ - start_time_).count();
    metadata.push_back(Field{.key = "duration_ms", .value = duration_ms});
    logger_.info("service.started", "Service started.", std::move(metadata));
}

void ServiceLifecycle::mark_failed(LogError error, std::vector<Field> metadata) const {
    logger_.fatal("service.failed", "Service encountered a fatal error.", std::move(error),
                  std::move(metadata));
    logger_.flush();
}

void ServiceLifecycle::stop(std::string_view reason, std::vector<Field> metadata) const {
    metadata.push_back(Field{.key = "reason", .value = std::string(reason)});
    logger_.info("service.stopping", "Service stopping.", std::move(metadata));

    const auto reference = started_time_.value_or(start_time_);
    const double uptime_ms =
        std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - reference)
            .count();
    logger_.info("service.stopped", "Service stopped.",
                 {
                     Field{.key = "reason", .value = std::string(reason)},
                     Field{.key = "uptime_ms", .value = uptime_ms},
                 });
    logger_.close();
}

}
