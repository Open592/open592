#include "open592/jagmisc/system_info.hpp"

namespace open592::jagmisc {

std::expected<std::chrono::milliseconds, SystemError>
ping_ipv4(std::array<std::uint8_t, 4>, std::chrono::milliseconds) noexcept {
    return std::unexpected(SystemError::Unsupported);
}

}
