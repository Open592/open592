#include "open592/jagmisc/system_info.hpp"

#include <algorithm>
#include <array>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <expected>
#include <limits>

#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <winsock2.h>

#define OPEN592_WIN32_IPHLPAPI 1
#include <iphlpapi.h>

#define OPEN592_WIN32_ICMPAPI 1
#include <icmpapi.h>

namespace open592::jagmisc {

namespace {

class IcmpHandleGuard final {
  public:
    explicit IcmpHandleGuard(HANDLE handle) noexcept : handle_(handle) {
    }

    ~IcmpHandleGuard() noexcept {
        if (handle_ != INVALID_HANDLE_VALUE && handle_ != nullptr) {
            IcmpCloseHandle(handle_);
        }
    }

    IcmpHandleGuard(const IcmpHandleGuard&) = delete;
    IcmpHandleGuard& operator=(const IcmpHandleGuard&) = delete;

    [[nodiscard]] HANDLE get() const noexcept {
        return handle_;
    }

    [[nodiscard]] bool valid() const noexcept {
        return handle_ != INVALID_HANDLE_VALUE && handle_ != nullptr;
    }

  private:
    HANDLE handle_;
};

[[nodiscard]] SystemError map_icmp_status(ULONG status) noexcept {
    switch (status) {
    case IP_REQ_TIMED_OUT:
        return SystemError::Timeout;
    case IP_DEST_NET_UNREACHABLE:
    case IP_DEST_HOST_UNREACHABLE:
    case IP_DEST_PROT_UNREACHABLE:
    case IP_DEST_PORT_UNREACHABLE:
    case IP_TTL_EXPIRED_TRANSIT:
    case IP_TTL_EXPIRED_REASSEM:
        return SystemError::Unreachable;
    default:
        return SystemError::QueryFailed;
    }
}

}

std::expected<std::chrono::milliseconds, SystemError>
ping_ipv4(std::array<std::uint8_t, 4> address, std::chrono::milliseconds timeout) noexcept {
    const IcmpHandleGuard icmp{IcmpCreateFile()};
    if (!icmp.valid()) {
        return std::unexpected(SystemError::QueryFailed);
    }

    IPAddr destination = 0U;
    std::memcpy(&destination, address.data(), sizeof(destination));

    constexpr std::size_t kPayloadSize = 32U;
    std::array<std::uint8_t, kPayloadSize> payload{};
    for (std::size_t index = 0U; index < payload.size(); ++index) {
        payload[index] = static_cast<std::uint8_t>('a' + (index % 26U));
    }

    constexpr std::size_t kReplyBufferSize = sizeof(ICMP_ECHO_REPLY) + kPayloadSize + 64U;
    alignas(ICMP_ECHO_REPLY) std::array<std::byte, kReplyBufferSize> reply_buffer{};

    const auto clamped_timeout = std::clamp<std::int64_t>(
        timeout.count(), 1, static_cast<std::int64_t>(std::numeric_limits<DWORD>::max()));

    const DWORD reply_count =
        IcmpSendEcho(icmp.get(), destination, payload.data(), static_cast<WORD>(payload.size()),
                     nullptr, reply_buffer.data(), static_cast<DWORD>(reply_buffer.size()),
                     static_cast<DWORD>(clamped_timeout));

    if (reply_count == 0U) {
        return std::unexpected(map_icmp_status(GetLastError()));
    }

    ICMP_ECHO_REPLY reply{};
    std::memcpy(&reply, reply_buffer.data(), sizeof(reply));
    if (reply.Status != IP_SUCCESS) {
        return std::unexpected(map_icmp_status(reply.Status));
    }

    return std::chrono::milliseconds{static_cast<std::int64_t>(reply.RoundTripTime)};
}

}
