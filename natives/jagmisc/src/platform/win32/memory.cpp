#include "open592/jagmisc/system_info.hpp"

#define WIN32_LEAN_AND_MEAN
#include <windows.h>

namespace open592::jagmisc {

std::expected<MemorySnapshot, SystemError> query_memory() noexcept {
    MEMORYSTATUSEX status{};
    status.dwLength = sizeof(status);
    if (GlobalMemoryStatusEx(&status) == 0) {
        return std::unexpected(SystemError::QueryFailed);
    }
    return MemorySnapshot{
        .total_bytes = static_cast<std::uint64_t>(status.ullTotalPhys),
        .available_bytes = static_cast<std::uint64_t>(status.ullAvailPhys),
    };
}

}
