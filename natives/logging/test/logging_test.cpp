#include "open592/logging/logger.hpp"

#include <cstdlib>
#include <filesystem>

namespace {

bool verify_prefix_overrides_and_json() {
    auto sink = std::make_shared<open592::logging::MemorySink>();
    open592::logging::LogConfig config{
        .service = "natives.jaggl",
        .level = open592::logging::LogLevel::Warn,
        .overrides = {{"jaggl.context", open592::logging::LogLevel::Trace}},
        .log_dir = std::nullopt,
        .max_bytes = open592::logging::kDefaultMaxBytes,
        .max_files = open592::logging::kDefaultMaxFiles,
        .console_mode = open592::logging::ConsoleLogMode::Off,
    };

    const open592::logging::Logger root(config, "jaggl", {sink});
    const open592::logging::Logger context = root.child("context", open592::logging::LogContext{
                                                                       .trace_id = "trace-7",
                                                                       .session_id = "sess-7",
                                                                       .tick = 42U,
                                                                   });

    root.info("jaggl.skip", "Filtered at warn.");
    context.trace(
        "context.created", "Created OpenGL \"compat\" context.",
        {open592::logging::Field{.key = "samples", .value = static_cast<std::int64_t>(4)}});

    const auto lines = sink->lines();
    if (lines.size() != 1U) {
        return false;
    }
    const std::string& json = lines.front();
    return json.find("\"schema\":1") != std::string::npos &&
           json.find("\"service\":\"natives.jaggl\"") != std::string::npos &&
           json.find("\"component\":\"jaggl.context\"") != std::string::npos &&
           json.find("\"severity\":1") != std::string::npos &&
           json.find("\"trace_id\":\"trace-7\"") != std::string::npos &&
           json.find("\"session_id\":\"sess-7\"") != std::string::npos &&
           json.find("\"tick\":42") != std::string::npos &&
           json.find("\\\"compat\\\"") != std::string::npos;
}

bool verify_file_rotation_and_lifecycle() {
    const auto temp_dir = std::filesystem::temp_directory_path() / "open592_logging_test_rotation";
    std::error_code ec;
    std::filesystem::remove_all(temp_dir, ec);

    open592::logging::LogConfig config{
        .service = "natives.jagmisc",
        .level = open592::logging::LogLevel::Info,
        .overrides = {},
        .log_dir = temp_dir,
        .max_bytes = 240U,
        .max_files = 2U,
        .console_mode = open592::logging::ConsoleLogMode::Off,
    };

    {
        const auto logger = open592::logging::Logger::create(config, "lifecycle");
        open592::logging::ServiceLifecycle lifecycle(logger);
        lifecycle.mark_started();
        for (int index = 0; index < 6; ++index) {
            logger.info("probe.tick", "Emitted native probe.",
                        {open592::logging::Field{.key = "index",
                                                 .value = static_cast<std::int64_t>(index)}});
        }
        lifecycle.stop("test_done");
    }

    const bool ok = std::filesystem::exists(temp_dir / "natives.jagmisc.ndjson") &&
                    std::filesystem::exists(temp_dir / "natives.jagmisc.1.ndjson") &&
                    std::filesystem::exists(temp_dir / "natives.jagmisc.2.ndjson") &&
                    !std::filesystem::exists(temp_dir / "natives.jagmisc.3.ndjson");

    std::filesystem::remove_all(temp_dir, ec);
    return ok;
}

bool verify_build_metadata() {
    const auto& current = open592::logging::current_build_info();
    if (current.version != "0.0.1" || current.commit.empty()) {
        return false;
    }
    if (current.dirty && (!current.dirty_hash.has_value() || current.dirty_hash->size() != 64U)) {
        return false;
    }
    if (!current.dirty && current.dirty_hash.has_value()) {
        return false;
    }

    const open592::logging::BuildInfo clean_build{
        .version = "0.0.1",
        .commit = "0123456789abcdef0123456789abcdef01234567",
        .dirty = false,
        .dirty_hash = std::nullopt,
    };
    const open592::logging::BuildInfo dirty_build{
        .version = "0.0.1",
        .commit = "0123456789abcdef0123456789abcdef01234567",
        .dirty = true,
        .dirty_hash = std::string(64U, 'a'),
    };

    if (open592::logging::format_build_tag(clean_build) != "0.0.1+0123456789ab") {
        return false;
    }
    if (open592::logging::format_build_tag(dirty_build) !=
        "0.0.1+0123456789ab.dirty.aaaaaaaaaaaa") {
        return false;
    }

    auto sink = std::make_shared<open592::logging::MemorySink>();
    open592::logging::LogConfig clean_config{
        .service = "natives.sw3d",
        .level = open592::logging::LogLevel::Info,
        .overrides = {},
        .log_dir = std::nullopt,
        .max_bytes = open592::logging::kDefaultMaxBytes,
        .max_files = open592::logging::kDefaultMaxFiles,
        .console_mode = open592::logging::ConsoleLogMode::Off,
        .build = clean_build,
    };
    open592::logging::LogConfig dirty_config = clean_config;
    dirty_config.build = dirty_build;

    const open592::logging::Logger clean_logger(clean_config, "lifecycle", {sink});
    const open592::logging::Logger dirty_logger(dirty_config, "lifecycle", {sink});
    clean_logger.info("build.clean", "Clean build.");
    dirty_logger.child("sub").info("build.dirty", "Dirty build.");

    const auto lines = sink->lines();
    if (lines.size() != 2U) {
        return false;
    }
    const bool clean_ok =
        lines[0].find("\"build\":{\"version\":\"0.0.1\",\"commit\":"
                      "\"0123456789abcdef0123456789abcdef01234567\",\"dirty\":false}") !=
            std::string::npos &&
        lines[0].find("dirty_hash") == std::string::npos;
    const bool dirty_ok = lines[1].find("\"dirty\":true,\"dirty_hash\":\"" + std::string(64U, 'a') +
                                        "\"}") != std::string::npos;
    return clean_ok && dirty_ok;
}

}

int main() {
    if (!verify_prefix_overrides_and_json()) {
        return EXIT_FAILURE;
    }
    if (!verify_file_rotation_and_lifecycle()) {
        return EXIT_FAILURE;
    }
    if (!verify_build_metadata()) {
        return EXIT_FAILURE;
    }
    return EXIT_SUCCESS;
}
