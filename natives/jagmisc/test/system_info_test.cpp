#include "open592/jagmisc/system_info.hpp"

#include <array>
#include <chrono>
#include <cstdlib>

int main() {
    const auto first = open592::jagmisc::monotonic_time();
    const auto second = open592::jagmisc::monotonic_time();
    if (second < first) {
        return EXIT_FAILURE;
    }

    const auto memory = open592::jagmisc::query_memory();
    if (!memory.has_value()) {
        return EXIT_FAILURE;
    }
    if (memory->total_bytes == 0 || memory->available_bytes > memory->total_bytes) {
        return EXIT_FAILURE;
    }

    const auto ping = open592::jagmisc::ping_ipv4(std::array<std::uint8_t, 4>{127U, 0U, 0U, 1U},
                                                  std::chrono::milliseconds{1000});
    if (ping.has_value()) {
        if (ping->count() < 0) {
            return EXIT_FAILURE;
        }
    } else if (ping.error() != open592::jagmisc::SystemError::Unsupported &&
               ping.error() != open592::jagmisc::SystemError::Timeout &&
               ping.error() != open592::jagmisc::SystemError::Unreachable) {
        return EXIT_FAILURE;
    }

    return EXIT_SUCCESS;
}
