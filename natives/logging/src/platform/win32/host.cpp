#include "platform_host.hpp"

#define WIN32_LEAN_AND_MEAN
#include <cstdlib>
#include <memory>
#include <windows.h>

namespace open592::logging::platform {

std::uint32_t current_process_id() noexcept {
    return static_cast<std::uint32_t>(GetCurrentProcessId());
}

std::string current_hostname() {
    char buffer[256]{};
    DWORD size = static_cast<DWORD>(sizeof(buffer));
    if (GetComputerNameExA(ComputerNameDnsHostname, buffer, &size) == 0 || size == 0) {
        return "unknown";
    }
    return std::string(buffer, static_cast<std::size_t>(size));
}

std::optional<std::string> read_env(std::string_view key) {
    const std::string key_copy(key);
    char* raw_value = nullptr;
    std::size_t length = 0U;
    if (_dupenv_s(&raw_value, &length, key_copy.c_str()) != 0 || raw_value == nullptr) {
        return std::nullopt;
    }
    const std::unique_ptr<char, decltype(&std::free)> guard(raw_value, &std::free);
    return std::string(raw_value);
}

}
