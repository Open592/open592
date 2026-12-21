#include "open592/jagmisc/system_info.hpp"

#include <mach/mach.h>
#include <sys/sysctl.h>

namespace open592::jagmisc {

std::expected<MemorySnapshot, SystemError> query_memory() noexcept {
    std::uint64_t total_bytes = 0;
    std::size_t length = sizeof(total_bytes);
    if (sysctlbyname("hw.memsize", &total_bytes, &length, nullptr, 0) != 0) {
        return std::unexpected(SystemError::QueryFailed);
    }

    vm_size_t page_size = 0;
    const mach_port_t host = mach_host_self();
    if (host_page_size(host, &page_size) != KERN_SUCCESS) {
        return std::unexpected(SystemError::QueryFailed);
    }

    vm_statistics64_data_t vm_stat{};
    mach_msg_type_number_t count = HOST_VM_INFO64_COUNT;
    const kern_return_t result =
        host_statistics64(host, HOST_VM_INFO64, reinterpret_cast<host_info64_t>(&vm_stat), &count);
    if (result != KERN_SUCCESS) {
        return std::unexpected(SystemError::QueryFailed);
    }

    const auto free_pages = static_cast<std::uint64_t>(vm_stat.free_count) +
                            static_cast<std::uint64_t>(vm_stat.inactive_count);
    return MemorySnapshot{
        .total_bytes = total_bytes,
        .available_bytes = free_pages * static_cast<std::uint64_t>(page_size),
    };
}

}
