#include "open592/jagmisc/system_info.hpp"
#include "open592/logging/logger.hpp"

#include <array>
#include <chrono>
#include <cstdint>
#include <jni.h>
#include <limits>
#include <memory>
#include <mutex>

namespace {

std::mutex g_logger_mutex;
std::unique_ptr<open592::logging::Logger> g_logger;

open592::logging::Logger& ensure_logger() {
    std::scoped_lock lock{g_logger_mutex};
    if (g_logger == nullptr) {
        auto config = open592::logging::load_config_from_env("jagmisc");
        g_logger = std::make_unique<open592::logging::Logger>(
            open592::logging::Logger::create(config, "jagmisc"));
    }
    return *g_logger;
}

[[nodiscard]] jint map_ping_error(open592::jagmisc::SystemError error) noexcept {
    switch (error) {
    case open592::jagmisc::SystemError::Timeout:
        return -1;
    case open592::jagmisc::SystemError::Unreachable:
        return -2;
    case open592::jagmisc::SystemError::Unsupported:
        return -3;
    case open592::jagmisc::SystemError::QueryFailed:
        return -4;
    }
    return -4;
}

}

extern "C" {

JNIEXPORT jboolean JNICALL Java_jagex3_jagmisc_jagmisc_init(JNIEnv*, jclass) {
    try {
        auto& logger = ensure_logger();
        logger.debug("jagmisc.initialized", "Initialized jagmisc native bridge.");
        return JNI_TRUE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL Java_jagex3_jagmisc_jagmisc_Quit0(JNIEnv*, jclass) {
    try {
        std::scoped_lock lock{g_logger_mutex};
        if (g_logger != nullptr) {
            g_logger->debug("jagmisc.shutdown", "Shutting down jagmisc native bridge.");
            g_logger->close();
            g_logger.reset();
        }
    } catch (...) {
    }
}

JNIEXPORT jlong JNICALL Java_jagex3_jagmisc_jagmisc_nanoTime(JNIEnv*, jclass) {
    return static_cast<jlong>(open592::jagmisc::monotonic_time().count());
}

JNIEXPORT jlong JNICALL Java_jagex3_jagmisc_jagmisc_getTotalPhysicalMemory(JNIEnv*, jclass) {
    const auto snapshot = open592::jagmisc::query_memory();
    if (!snapshot.has_value()) {
        return -1;
    }
    return static_cast<jlong>(snapshot->total_bytes);
}

JNIEXPORT jlong JNICALL Java_jagex3_jagmisc_jagmisc_getAvailablePhysicalMemory(JNIEnv*, jclass) {
    const auto snapshot = open592::jagmisc::query_memory();
    if (!snapshot.has_value()) {
        return -1;
    }
    return static_cast<jlong>(snapshot->available_bytes);
}

JNIEXPORT jint JNICALL Java_jagex3_jagmisc_jagmisc_ping0(JNIEnv*, jclass, jbyte b0, jbyte b1,
                                                         jbyte b2, jbyte b3, jlong timeout_ms) {
    const std::array<std::uint8_t, 4> address{
        static_cast<std::uint8_t>(b0),
        static_cast<std::uint8_t>(b1),
        static_cast<std::uint8_t>(b2),
        static_cast<std::uint8_t>(b3),
    };
    const auto result = open592::jagmisc::ping_ipv4(address, std::chrono::milliseconds{timeout_ms});
    if (!result.has_value()) {
        return map_ping_error(result.error());
    }
    const auto count = result->count();
    if (count < 0) {
        return 0;
    }
    if (count > static_cast<std::int64_t>(std::numeric_limits<jint>::max())) {
        return std::numeric_limits<jint>::max();
    }
    return static_cast<jint>(count);
}
}
