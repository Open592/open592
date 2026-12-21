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

}

int main() {
    if (!verify_prefix_overrides_and_json()) {
        return EXIT_FAILURE;
    }
    if (!verify_file_rotation_and_lifecycle()) {
        return EXIT_FAILURE;
    }
    return EXIT_SUCCESS;
}
