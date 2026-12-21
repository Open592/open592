#pragma once

#include <array>
#include <chrono>
#include <cstdint>
#include <expected>

namespace open592::jagmisc {

/** Error codes returned by host system queries and ICMP probes. */
enum class SystemError : std::uint8_t {
    /** The underlying operating system call failed to report the requested metric. */
    QueryFailed,
    /** The remote host did not reply within the requested timeout interval. */
    Timeout,
    /** The remote host or network could not be reached. */
    Unreachable,
    /** The operation is not supported without elevated privileges on this platform. */
    Unsupported,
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

/** Sends an ICMPv4 echo request to {@code address} and returns the round-trip latency. */
[[nodiscard]] std::expected<std::chrono::milliseconds, SystemError>
ping_ipv4(std::array<std::uint8_t, 4> address, std::chrono::milliseconds timeout) noexcept;

}
