#include "open592/sw3d/heap.hpp"

#include <atomic>
#include <cstddef>

namespace open592::sw3d {

MemoryHeap::MemoryHeap(std::size_t capacity_bytes) noexcept : capacity_bytes_(capacity_bytes) {
}

void MemoryHeap::track_allocation(std::size_t bytes) noexcept {
    tracked_bytes_.fetch_add(bytes, std::memory_order_relaxed);
}

void MemoryHeap::track_deallocation(std::size_t bytes) noexcept {
    std::size_t current = tracked_bytes_.load(std::memory_order_relaxed);
    while (current > 0U) {
        const std::size_t next = current > bytes ? current - bytes : 0U;
        if (tracked_bytes_.compare_exchange_weak(current, next, std::memory_order_relaxed)) {
            break;
        }
    }
}

void MemoryHeap::maintain() noexcept {
}

void MemoryHeap::reset() noexcept {
    tracked_bytes_.store(0U, std::memory_order_relaxed);
}

std::size_t MemoryHeap::capacity_bytes() const noexcept {
    return capacity_bytes_;
}

std::size_t MemoryHeap::tracked_bytes() const noexcept {
    return tracked_bytes_.load(std::memory_order_relaxed);
}

}
