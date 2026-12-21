#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>

namespace open592::sw3d {

/** Tracked native memory pool handle corresponding to client class {@code na}. */
class MemoryHeap final {
  public:
    /** Constructs a memory heap with the requested byte capacity budget. */
    explicit MemoryHeap(std::size_t capacity_bytes) noexcept;

    /** Releases heap bookkeeping state. */
    ~MemoryHeap() noexcept = default;

    MemoryHeap(const MemoryHeap&) = delete;
    MemoryHeap& operator=(const MemoryHeap&) = delete;

    /** Records an allocation of {@code bytes} against this heap's accounting counters. */
    void track_allocation(std::size_t bytes) noexcept;

    /** Records a deallocation of {@code bytes} against this heap's accounting counters. */
    void track_deallocation(std::size_t bytes) noexcept;

    /** Performs periodic heap maintenance invoked on client frame ticks. */
    void maintain() noexcept;

    /** Resets heap tracking counters during toolkit shutdown. */
    void reset() noexcept;

    /** Returns the configured capacity hint in bytes. */
    [[nodiscard]] std::size_t capacity_bytes() const noexcept;

    /** Returns the total currently tracked allocation size in bytes. */
    [[nodiscard]] std::size_t tracked_bytes() const noexcept;

  private:
    std::size_t capacity_bytes_ = 0U;
    std::atomic<std::size_t> tracked_bytes_{0U};
};

}
