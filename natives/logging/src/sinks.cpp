#include "open592/logging/logger.hpp"

#include <format>
#include <iostream>
#include <stdexcept>

namespace open592::logging {

RotatingFileSink::RotatingFileSink(std::filesystem::path log_dir, std::string_view service,
                                   std::uint64_t max_bytes, std::uint32_t max_files)
    : active_path_(log_dir / (std::string(service) + ".ndjson")), max_bytes_(max_bytes),
      max_files_(max_files) {
    if (max_bytes_ == 0U) {
        throw std::invalid_argument("max_bytes must be greater than zero.");
    }
    std::filesystem::create_directories(log_dir);
    open_active_file();
}

RotatingFileSink::~RotatingFileSink() {
    close();
}

const std::filesystem::path& RotatingFileSink::active_path() const noexcept {
    return active_path_;
}

void RotatingFileSink::write(const LogRecord& record, std::string_view json_line) {
    const std::uint64_t payload_size = static_cast<std::uint64_t>(json_line.size()) + 1U;
    std::scoped_lock lock(mutex_);
    if (current_size_ > 0U && current_size_ + payload_size > max_bytes_) {
        rotate();
    }
    if (!stream_.is_open()) {
        open_active_file();
    }
    stream_.write(json_line.data(), static_cast<std::streamsize>(json_line.size()));
    stream_.put('\n');
    current_size_ += payload_size;
    if (static_cast<std::uint8_t>(record.level) >= static_cast<std::uint8_t>(LogLevel::Error)) {
        stream_.flush();
    }
}

void RotatingFileSink::flush() {
    std::scoped_lock lock(mutex_);
    if (stream_.is_open()) {
        stream_.flush();
    }
}

void RotatingFileSink::close() {
    std::scoped_lock lock(mutex_);
    close_active_file();
}

void RotatingFileSink::open_active_file() {
    std::error_code ec;
    current_size_ = std::filesystem::exists(active_path_, ec)
                        ? static_cast<std::uint64_t>(std::filesystem::file_size(active_path_, ec))
                        : 0U;
    stream_.open(active_path_, std::ios::binary | std::ios::app);
}

void RotatingFileSink::close_active_file() {
    if (stream_.is_open()) {
        stream_.flush();
        stream_.close();
    }
}

std::filesystem::path RotatingFileSink::rotated_path(std::uint32_t index) const {
    const std::string filename = active_path_.filename().string();
    const std::string stem =
        filename.substr(0U, filename.size() - std::string_view(".ndjson").size());
    return active_path_.parent_path() / (stem + "." + std::to_string(index) + ".ndjson");
}

void RotatingFileSink::rotate() {
    close_active_file();
    std::error_code ec;
    if (max_files_ == 0U) {
        std::filesystem::remove(active_path_, ec);
        open_active_file();
        return;
    }

    std::filesystem::remove(rotated_path(max_files_), ec);
    for (std::uint32_t index = max_files_; index > 1U; --index) {
        const auto source = rotated_path(index - 1U);
        const auto destination = rotated_path(index);
        if (std::filesystem::exists(source, ec)) {
            std::filesystem::rename(source, destination, ec);
        }
    }

    if (std::filesystem::exists(active_path_, ec)) {
        std::filesystem::rename(active_path_, rotated_path(1U), ec);
    }

    open_active_file();
}

ConsoleSink::ConsoleSink(ConsoleLogMode mode) noexcept : mode_(mode) {
}

void ConsoleSink::write(const LogRecord& record, std::string_view json_line) {
    if (mode_ == ConsoleLogMode::Off) {
        return;
    }
    std::scoped_lock lock(mutex_);
    if (mode_ == ConsoleLogMode::Json) {
        std::cerr << json_line << '\n';
        return;
    }
    const auto micros = std::chrono::floor<std::chrono::microseconds>(record.timestamp);
    std::cerr << std::format("{:%FT%T}Z {:<5} [{}/{}] {}: {}\n", micros, level_label(record.level),
                             record.service, record.component, record.event, record.message);
}

void ConsoleSink::flush() {
    std::scoped_lock lock(mutex_);
    std::cerr.flush();
}

void ConsoleSink::close() {
    flush();
}

std::vector<LogRecord> MemorySink::records() const {
    std::scoped_lock lock(mutex_);
    return records_;
}

std::vector<std::string> MemorySink::lines() const {
    std::scoped_lock lock(mutex_);
    return lines_;
}

void MemorySink::write(const LogRecord& record, std::string_view json_line) {
    std::scoped_lock lock(mutex_);
    records_.push_back(record);
    lines_.emplace_back(json_line);
}

void MemorySink::flush() {
}

void MemorySink::close() {
}

}
