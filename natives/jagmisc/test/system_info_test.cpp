#include "open592/jagmisc/system_info.hpp"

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

    return EXIT_SUCCESS;
}
