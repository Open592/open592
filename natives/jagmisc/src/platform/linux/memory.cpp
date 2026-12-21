#include "open592/jagmisc/system_info.hpp"

#include <sys/sysinfo.h>

namespace open592::jagmisc {

std::expected<MemorySnapshot, SystemError> query_memory() noexcept {
    struct sysinfo info{};
    if (sysinfo(&info) != 0) {
        return std::unexpected(SystemError::QueryFailed);
    }
    const auto unit = static_cast<std::uint64_t>(info.mem_unit);
    return MemorySnapshot{
        .total_bytes = static_cast<std::uint64_t>(info.totalram) * unit,
        .available_bytes = static_cast<std::uint64_t>(info.freeram) * unit,
    };
}

}
