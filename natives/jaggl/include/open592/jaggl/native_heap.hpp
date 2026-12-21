#pragma once

#include <cstddef>
#include <cstdint>
#include <expected>
#include <memory>
#include <mutex>
#include <span>
#include <vector>

namespace open592::jaggl {

/** Error codes returned by {@link NativeHeap} allocation and memory transfer operations. */
enum class HeapError : std::uint8_t {
    /** Requested allocation size is invalid or exceeds platform limits. */
    InvalidSize,
    /** Supplied buffer handle does not reference a live allocation. */
    InvalidHandle,
    /** Requested offset and length exceed the bounds of the target buffer. */
    OutOfBounds,
    /** Native aligned memory allocation failed. */
    AllocationFailed,
};

/** Thread-safe handle-backed 16-byte-aligned native memory heap for OpenGL streaming buffers. */
class NativeHeap final {
  public:
    /** Constructs a native heap with an optional initial capacity hint in bytes. */
    explicit NativeHeap(std::size_t initial_capacity_bytes = 0U) noexcept;

    /** Releases all live native allocations owned by the heap. */
    ~NativeHeap() noexcept;

    NativeHeap(const NativeHeap&) = delete;
    NativeHeap& operator=(const NativeHeap&) = delete;
    NativeHeap(NativeHeap&&) = delete;
    NativeHeap& operator=(NativeHeap&&) = delete;

    /** Allocates a 16-byte-aligned buffer of {@code size_bytes} and returns its 1-based handle. */
    [[nodiscard]] std::expected<std::int32_t, HeapError>
    allocate_buffer(std::size_t size_bytes) noexcept;

    /** Frees the native buffer identified by {@code handle} and recycles its handle slot. */
    [[nodiscard]] std::expected<void, HeapError> deallocate_buffer(std::int32_t handle) noexcept;

    /** Returns the stable virtual memory address of the buffer identified by {@code handle}. */
    [[nodiscard]] std::expected<std::uintptr_t, HeapError>
    buffer_address(std::int32_t handle) const noexcept;

    /** Copies {@code source} bytes into {@code handle} starting at byte {@code offset}. */
    [[nodiscard]] std::expected<void, HeapError> put(std::int32_t handle, std::size_t offset,
                                                     std::span<const std::byte> source) noexcept;

    /** Copies bytes out of {@code handle} starting at byte {@code offset} into {@code destination}.
     */
    [[nodiscard]] std::expected<void, HeapError>
    get(std::int32_t handle, std::size_t offset, std::span<std::byte> destination) const noexcept;

    /** Returns the initial capacity hint provided when the heap was constructed. */
    [[nodiscard]] std::size_t capacity_bytes() const noexcept;

    /** Returns the total logical bytes currently allocated across live buffers. */
    [[nodiscard]] std::size_t allocated_bytes() const noexcept;

    /** Returns the number of live buffers owned by the heap. */
    [[nodiscard]] std::size_t live_buffer_count() const noexcept;

    /** Releases all live allocations and resets internal handle tracking. */
    void clear() noexcept;

  private:
    struct AlignedDeleter final {
        void operator()(std::byte* pointer) const noexcept;
    };

    struct BufferSlot final {
        std::unique_ptr<std::byte[], AlignedDeleter> storage;
        std::size_t size = 0U;
        bool in_use = false;
    };

    [[nodiscard]] const BufferSlot* lookup_slot_locked(std::int32_t handle) const noexcept;
    [[nodiscard]] BufferSlot* lookup_slot_locked(std::int32_t handle) noexcept;

    mutable std::mutex mutex_;
    std::size_t capacity_bytes_;
    std::size_t allocated_bytes_ = 0U;
    std::size_t live_buffers_ = 0U;
    std::vector<BufferSlot> slots_;
    std::vector<std::int32_t> free_handles_;
};

}
