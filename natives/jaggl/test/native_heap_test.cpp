#include "open592/jaggl/gl_dispatch.hpp"
#include "open592/jaggl/native_heap.hpp"

#include <array>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <set>
#include <string_view>

namespace {

void dummy_gl_proc() {
}

bool test_native_heap_lifecycle() {
    open592::jaggl::NativeHeap heap{4096U};
    if (heap.capacity_bytes() != 4096U || heap.allocated_bytes() != 0U ||
        heap.live_buffer_count() != 0U) {
        return false;
    }

    const auto handle_a = heap.allocate_buffer(64U);
    const auto handle_b = heap.allocate_buffer(128U);
    if (!handle_a.has_value() || !handle_b.has_value()) {
        return false;
    }
    if (*handle_a != 1 || *handle_b != 2) {
        return false;
    }
    if (heap.live_buffer_count() != 2U || heap.allocated_bytes() != 192U) {
        return false;
    }

    const auto addr_a = heap.buffer_address(*handle_a);
    const auto addr_b = heap.buffer_address(*handle_b);
    if (!addr_a.has_value() || !addr_b.has_value() || *addr_a == 0U || *addr_b == 0U ||
        *addr_a == *addr_b) {
        return false;
    }
    if ((*addr_a % 16U) != 0U || (*addr_b % 16U) != 0U) {
        return false;
    }

    std::array<std::byte, 16> payload{};
    for (std::size_t index = 0U; index < payload.size(); ++index) {
        payload[index] = static_cast<std::byte>(index * 7U + 3U);
    }

    if (!heap.put(*handle_a, 12U, payload).has_value()) {
        return false;
    }

    std::array<std::byte, 16> roundtrip{};
    if (!heap.get(*handle_a, 12U, roundtrip).has_value()) {
        return false;
    }
    if (roundtrip != payload) {
        return false;
    }

    const auto oob_put = heap.put(*handle_a, 60U, payload);
    if (oob_put.has_value() || oob_put.error() != open592::jaggl::HeapError::OutOfBounds) {
        return false;
    }

    const auto oob_get = heap.get(*handle_a, 64U, roundtrip);
    if (oob_get.has_value() || oob_get.error() != open592::jaggl::HeapError::OutOfBounds) {
        return false;
    }

    const auto invalid_get = heap.get(999, 0U, roundtrip);
    if (invalid_get.has_value() ||
        invalid_get.error() != open592::jaggl::HeapError::InvalidHandle) {
        return false;
    }

    if (!heap.deallocate_buffer(*handle_a).has_value()) {
        return false;
    }
    if (heap.live_buffer_count() != 1U || heap.allocated_bytes() != 128U) {
        return false;
    }
    if (heap.buffer_address(*handle_a).has_value()) {
        return false;
    }

    const auto addr_b_after = heap.buffer_address(*handle_b);
    if (!addr_b_after.has_value() || *addr_b_after != *addr_b) {
        return false;
    }

    const auto reused = heap.allocate_buffer(32U);
    if (!reused.has_value() || *reused != *handle_a) {
        return false;
    }
    if (heap.live_buffer_count() != 2U || heap.allocated_bytes() != 160U) {
        return false;
    }

    heap.clear();
    if (heap.live_buffer_count() != 0U || heap.allocated_bytes() != 0U) {
        return false;
    }

    return true;
}

bool test_gl_dispatch_table() {
    const auto table = open592::jaggl::GlDispatch::symbol_table();
    if (table.size() != 145U) {
        return false;
    }

    std::set<std::string_view> unique_names;
    for (const auto& entry : table) {
        if (entry.primary_name.empty()) {
            return false;
        }
        if (!unique_names.insert(entry.primary_name).second) {
            return false;
        }
    }

    constexpr std::array<std::string_view, 12> kRequiredSymbols{
        "glActiveTexture",         "glBufferDataARB",         "glCreateProgramObjectARB",
        "glCreateShaderObjectARB", "glBindFramebufferEXT",    "glBlitFramebufferEXT",
        "glGenProgramsARB",        "glProgramStringARB",      "glShaderSourceARB",
        "glGetInfoLogARB",         "glGetUniformLocationARB", "glTexImage3D",
    };
    for (const auto required : kRequiredSymbols) {
        if (!unique_names.contains(required)) {
            return false;
        }
    }

    open592::jaggl::GlDispatch dispatch{};
    if (dispatch.loaded_entry_point_count() != 0U) {
        return false;
    }

    const std::size_t loaded_all =
        dispatch.load([](std::string_view) noexcept { return &dummy_gl_proc; });
    if (loaded_all != table.size() || dispatch.loaded_entry_point_count() != table.size()) {
        return false;
    }

    const std::size_t loaded_fallback = dispatch.load([](std::string_view name) noexcept {
        return name == "glBufferData" ? &dummy_gl_proc : nullptr;
    });
    if (loaded_fallback != 1U || dispatch.buffer_data_arb == nullptr) {
        return false;
    }

    open592::jaggl::set_current_dispatch(&dispatch);
    if (open592::jaggl::current_dispatch() != &dispatch) {
        return false;
    }
    open592::jaggl::set_current_dispatch(nullptr);
    if (open592::jaggl::current_dispatch() != nullptr) {
        return false;
    }

    return true;
}

}

int main() {
    if (!test_native_heap_lifecycle()) {
        return EXIT_FAILURE;
    }
    if (!test_gl_dispatch_table()) {
        return EXIT_FAILURE;
    }
    return EXIT_SUCCESS;
}
