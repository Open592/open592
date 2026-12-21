#include "open592/jagmisc/system_info.hpp"

#include <chrono>

namespace open592::jagmisc {

std::chrono::nanoseconds monotonic_time() noexcept {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch());
}

}
