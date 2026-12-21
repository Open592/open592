#include "open592/jaggl/native_heap.hpp"

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <limits>
#include <new>

namespace open592::jaggl {

namespace {

constexpr std::size_t kBufferAlignment = 16U;
constexpr std::size_t kMinimumAllocationBytes = 16U;

}

void NativeHeap::AlignedDeleter::operator()(std::byte* pointer) const noexcept {
    if (pointer != nullptr) {
        ::operator delete(pointer, std::align_val_t{kBufferAlignment});
    }
}

NativeHeap::NativeHeap(std::size_t initial_capacity_bytes) noexcept
    : capacity_bytes_(initial_capacity_bytes) {
}

NativeHeap::~NativeHeap() noexcept {
    clear();
}

const NativeHeap::BufferSlot* NativeHeap::lookup_slot_locked(std::int32_t handle) const noexcept {
    if (handle <= 0) {
        return nullptr;
    }
    const auto index = static_cast<std::size_t>(handle - 1);
    if (index >= slots_.size()) {
        return nullptr;
    }
    const auto& slot = slots_[index];
    if (!slot.in_use) {
        return nullptr;
    }
    return &slot;
}

NativeHeap::BufferSlot* NativeHeap::lookup_slot_locked(std::int32_t handle) noexcept {
    if (handle <= 0) {
        return nullptr;
    }
    const auto index = static_cast<std::size_t>(handle - 1);
    if (index >= slots_.size()) {
        return nullptr;
    }
    auto& slot = slots_[index];
    if (!slot.in_use) {
        return nullptr;
    }
    return &slot;
}

std::expected<std::int32_t, HeapError>
NativeHeap::allocate_buffer(std::size_t size_bytes) noexcept {
    if (size_bytes > static_cast<std::size_t>(std::numeric_limits<std::int32_t>::max())) {
        return std::unexpected(HeapError::InvalidSize);
    }

    const std::size_t physical_bytes = std::max(size_bytes, kMinimumAllocationBytes);
    void* raw = ::operator new(physical_bytes, std::align_val_t{kBufferAlignment}, std::nothrow);
    if (raw == nullptr) {
        return std::unexpected(HeapError::AllocationFailed);
    }
    std::memset(raw, 0, physical_bytes);
    std::unique_ptr<std::byte[], AlignedDeleter> storage{static_cast<std::byte*>(raw)};

    std::scoped_lock lock{mutex_};
    try {
        std::int32_t handle = 0;
        if (!free_handles_.empty()) {
            handle = free_handles_.back();
            free_handles_.pop_back();
            auto& slot = slots_[static_cast<std::size_t>(handle - 1)];
            slot.storage = std::move(storage);
            slot.size = size_bytes;
            slot.in_use = true;
        } else {
            if (slots_.size() >=
                static_cast<std::size_t>(std::numeric_limits<std::int32_t>::max())) {
                return std::unexpected(HeapError::AllocationFailed);
            }
            slots_.push_back(BufferSlot{
                .storage = std::move(storage),
                .size = size_bytes,
                .in_use = true,
            });
            handle = static_cast<std::int32_t>(slots_.size());
        }
        allocated_bytes_ += size_bytes;
        live_buffers_ += 1U;
        return handle;
    } catch (...) {
        return std::unexpected(HeapError::AllocationFailed);
    }
}

std::expected<void, HeapError> NativeHeap::deallocate_buffer(std::int32_t handle) noexcept {
    std::scoped_lock lock{mutex_};
    auto* slot = lookup_slot_locked(handle);
    if (slot == nullptr) {
        return std::unexpected(HeapError::InvalidHandle);
    }
    allocated_bytes_ -= slot->size;
    live_buffers_ -= 1U;
    slot->storage.reset();
    slot->size = 0U;
    slot->in_use = false;
    try {
        free_handles_.push_back(handle);
    } catch (...) {
    }
    return {};
}

std::expected<std::uintptr_t, HeapError>
NativeHeap::buffer_address(std::int32_t handle) const noexcept {
    std::scoped_lock lock{mutex_};
    const auto* slot = lookup_slot_locked(handle);
    if (slot == nullptr) {
        return std::unexpected(HeapError::InvalidHandle);
    }
    return reinterpret_cast<std::uintptr_t>(slot->storage.get());
}

std::expected<void, HeapError> NativeHeap::put(std::int32_t handle, std::size_t offset,
                                               std::span<const std::byte> source) noexcept {
    std::scoped_lock lock{mutex_};
    auto* slot = lookup_slot_locked(handle);
    if (slot == nullptr) {
        return std::unexpected(HeapError::InvalidHandle);
    }
    if (offset > slot->size || source.size() > slot->size - offset) {
        return std::unexpected(HeapError::OutOfBounds);
    }
    if (!source.empty()) {
        std::memcpy(slot->storage.get() + offset, source.data(), source.size());
    }
    return {};
}

std::expected<void, HeapError> NativeHeap::get(std::int32_t handle, std::size_t offset,
                                               std::span<std::byte> destination) const noexcept {
    std::scoped_lock lock{mutex_};
    const auto* slot = lookup_slot_locked(handle);
    if (slot == nullptr) {
        return std::unexpected(HeapError::InvalidHandle);
    }
    if (offset > slot->size || destination.size() > slot->size - offset) {
        return std::unexpected(HeapError::OutOfBounds);
    }
    if (!destination.empty()) {
        std::memcpy(destination.data(), slot->storage.get() + offset, destination.size());
    }
    return {};
}

std::size_t NativeHeap::capacity_bytes() const noexcept {
    std::scoped_lock lock{mutex_};
    return capacity_bytes_;
}

std::size_t NativeHeap::allocated_bytes() const noexcept {
    std::scoped_lock lock{mutex_};
    return allocated_bytes_;
}

std::size_t NativeHeap::live_buffer_count() const noexcept {
    std::scoped_lock lock{mutex_};
    return live_buffers_;
}

void NativeHeap::clear() noexcept {
    std::scoped_lock lock{mutex_};
    slots_.clear();
    free_handles_.clear();
    allocated_bytes_ = 0U;
    live_buffers_ = 0U;
}

}
