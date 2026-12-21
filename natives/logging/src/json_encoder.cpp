#include "open592/logging/logger.hpp"

#include <cmath>
#include <format>

namespace open592::logging {

namespace {

void append_json_string(std::string& out, std::string_view value) {
    out.push_back('"');
    for (const unsigned char ch : value) {
        switch (ch) {
        case '"':
            out.append("\\\"");
            break;
        case '\\':
            out.append("\\\\");
            break;
        case '\b':
            out.append("\\b");
            break;
        case '\f':
            out.append("\\f");
            break;
        case '\n':
            out.append("\\n");
            break;
        case '\r':
            out.append("\\r");
            break;
        case '\t':
            out.append("\\t");
            break;
        default:
            if (ch < 0x20U) {
                out.append(std::format("\\u{:04x}", static_cast<unsigned int>(ch)));
            } else {
                out.push_back(static_cast<char>(ch));
            }
            break;
        }
    }
    out.push_back('"');
}

void append_string_field(std::string& out, std::string_view key, std::string_view value,
                         bool leading_comma) {
    if (leading_comma) {
        out.push_back(',');
    }
    append_json_string(out, key);
    out.push_back(':');
    append_json_string(out, value);
}

void append_uint_field(std::string& out, std::string_view key, std::uint64_t value,
                       bool leading_comma) {
    if (leading_comma) {
        out.push_back(',');
    }
    append_json_string(out, key);
    out.push_back(':');
    out.append(std::to_string(value));
}

void append_bool_field(std::string& out, std::string_view key, bool value, bool leading_comma) {
    if (leading_comma) {
        out.push_back(',');
    }
    append_json_string(out, key);
    out.push_back(':');
    out.append(value ? "true" : "false");
}

void append_field_value(std::string& out, const FieldValue& value) {
    std::visit(
        [&out](const auto& item) {
            using T = std::decay_t<decltype(item)>;
            if constexpr (std::is_same_v<T, std::string>) {
                append_json_string(out, item);
            } else if constexpr (std::is_same_v<T, std::int64_t>) {
                out.append(std::to_string(item));
            } else if constexpr (std::is_same_v<T, double>) {
                if (std::isfinite(item)) {
                    out.append(std::format("{:.6g}", item));
                } else {
                    out.append("null");
                }
            } else if constexpr (std::is_same_v<T, bool>) {
                out.append(item ? "true" : "false");
            } else {
                out.append("null");
            }
        },
        value);
}

std::string format_utc_timestamp(std::chrono::system_clock::time_point timestamp) {
    const auto micros = std::chrono::floor<std::chrono::microseconds>(timestamp);
    return std::format("{:%FT%T}Z", micros);
}

}

std::string encode_json_line(const LogRecord& record) {
    std::string out;
    out.reserve(256U);
    out.push_back('{');
    append_uint_field(out, "schema", record.schema, false);
    append_string_field(out, "ts", format_utc_timestamp(record.timestamp), true);
    append_string_field(out, "level", level_label(record.level), true);
    append_uint_field(out, "severity", static_cast<std::uint64_t>(record.level), true);
    append_string_field(out, "service", record.service, true);
    append_string_field(out, "component", record.component, true);
    append_string_field(out, "event", record.event, true);
    append_string_field(out, "msg", record.message, true);
    append_uint_field(out, "pid", record.pid, true);
    append_string_field(out, "host", record.host, true);

    out.append(",\"build\":{");
    append_string_field(out, "version", record.build.version, false);
    append_string_field(out, "commit", record.build.commit, true);
    append_bool_field(out, "dirty", record.build.dirty, true);
    if (record.build.dirty && record.build.dirty_hash.has_value()) {
        append_string_field(out, "dirty_hash", *record.build.dirty_hash, true);
    }
    out.push_back('}');

    if (record.context.trace_id.has_value()) {
        append_string_field(out, "trace_id", *record.context.trace_id, true);
    }
    if (record.context.session_id.has_value()) {
        append_string_field(out, "session_id", *record.context.session_id, true);
    }
    if (record.context.tick.has_value()) {
        append_uint_field(out, "tick", *record.context.tick, true);
    }

    if (!record.fields.empty()) {
        out.append(",\"fields\":{");
        bool first = true;
        for (const auto& field : record.fields) {
            if (!first) {
                out.push_back(',');
            }
            first = false;
            append_json_string(out, field.key);
            out.push_back(':');
            append_field_value(out, field.value);
        }
        out.push_back('}');
    }

    if (record.error.has_value()) {
        out.append(",\"error\":{");
        append_string_field(out, "type", record.error->type, false);
        append_string_field(out, "message", record.error->message, true);
        if (record.error->code.has_value()) {
            append_string_field(out, "code", *record.error->code, true);
        }
        if (record.error->stack.has_value()) {
            append_string_field(out, "stack", *record.error->stack, true);
        }
        out.push_back('}');
    }

    out.push_back('}');
    return out;
}

}
