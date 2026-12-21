#pragma once

#include <cstdint>
#include <optional>
#include <string>
#include <string_view>

namespace open592::logging::platform {

[[nodiscard]] std::uint32_t current_process_id() noexcept;

[[nodiscard]] std::string current_hostname();

[[nodiscard]] std::optional<std::string> read_env(std::string_view key);

}
