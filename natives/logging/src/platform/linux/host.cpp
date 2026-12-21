#include "platform_host.hpp"

#include <cstdlib>
#include <unistd.h>

namespace open592::logging::platform {

std::uint32_t current_process_id() noexcept {
    return static_cast<std::uint32_t>(getpid());
}

std::string current_hostname() {
    char buffer[256]{};
    if (gethostname(buffer, sizeof(buffer) - 1U) != 0) {
        return "unknown";
    }
    buffer[sizeof(buffer) - 1U] = '\0';
    return std::string(buffer);
}

std::optional<std::string> read_env(std::string_view key) {
    const std::string key_copy(key);
    const char* raw_value = std::getenv(key_copy.c_str());
    if (raw_value == nullptr) {
        return std::nullopt;
    }
    return std::string(raw_value);
}

}
