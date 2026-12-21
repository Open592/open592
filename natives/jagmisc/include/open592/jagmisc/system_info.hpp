#pragma once

#include <chrono>
#include <cstdint>
#include <expected>

namespace open592::jagmisc {

/** Error codes returned by host system queries. */
enum class SystemError : std::uint8_t {
    /** The underlying operating system call failed to report the requested metric. */
    QueryFailed,
};

/** Immutable snapshot of physical system memory reported by the host operating system. */
struct MemorySnapshot {
    /** Total physical RAM installed on the host in bytes. */
    std::uint64_t total_bytes;
    /** Currently available physical RAM on the host in bytes. */
    std::uint64_t available_bytes;
};

/** Returns a monotonic high-resolution timestamp suitable for frame pacing. */
[[nodiscard]] std::chrono::nanoseconds monotonic_time() noexcept;

/** Queries total and available physical system memory from the host platform backend. */
[[nodiscard]] std::expected<MemorySnapshot, SystemError> query_memory() noexcept;

}
