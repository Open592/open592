package org.open592.runtime.logging;

import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;

/** Encodes {@link LogRecord} instances into compact RFC 8259 JSON lines matching schema v1. */
public final class JsonLogEncoder {

    private JsonLogEncoder() {
    }

    /**
     * Encodes a {@link LogRecord} into a single-line JSON string without a trailing newline.
     *
     * @param record structured log record to serialize
     * @return compact JSON line
     */
    public static String encode(LogRecord record) {
        StringBuilder out = new StringBuilder(256);
        out.append('{');
        appendIntField(out, "schema", record.schema(), false);
        appendStringField(out, "ts", DateTimeFormatter.ISO_INSTANT.format(record.timestamp()),
                true);
        appendStringField(out, "level", record.level().label(), true);
        appendIntField(out, "severity", record.level().severity(), true);
        appendStringField(out, "service", record.service(), true);
        appendStringField(out, "component", record.component(), true);
        appendStringField(out, "event", record.event(), true);
        appendStringField(out, "msg", record.message(), true);
        appendLongField(out, "pid", record.pid(), true);
        appendStringField(out, "host", record.host(), true);

        BuildInfo build = record.build();
        out.append(",\"build\":{");
        appendStringField(out, "version", build.version(), false);
        appendStringField(out, "commit", build.commit(), true);
        appendBooleanField(out, "dirty", build.dirty(), true);
        if (build.dirty() && build.dirtyHash() != null) {
            appendStringField(out, "dirty_hash", build.dirtyHash(), true);
        }
        out.append('}');

        LogContext ctx = record.context();
        if (ctx.traceId() != null) {
            appendStringField(out, "trace_id", ctx.traceId(), true);
        }
        if (ctx.sessionId() != null) {
            appendStringField(out, "session_id", ctx.sessionId(), true);
        }
        if (ctx.tick() != null) {
            appendLongField(out, "tick", ctx.tick(), true);
        }
        if (!record.fields().isEmpty()) {
            out.append(",\"fields\":{");
            boolean first = true;
            for (Map.Entry<String, Object> entry : record.fields().entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                appendJsonString(out, entry.getKey());
                out.append(':');
                appendPrimitiveValue(out, entry.getValue());
            }
            out.append('}');
        }
        if (record.error() != null) {
            LogError err = record.error();
            out.append(",\"error\":{");
            appendStringField(out, "type", err.type(), false);
            appendStringField(out, "message", err.message(), true);
            if (err.code() != null) {
                appendStringField(out, "code", err.code(), true);
            }
            if (err.stack() != null) {
                appendStringField(out, "stack", err.stack(), true);
            }
            out.append('}');
        }
        out.append('}');
        return out.toString();
    }

    private static void appendStringField(StringBuilder out, String key, String value,
            boolean leadingComma) {
        if (leadingComma) {
            out.append(',');
        }
        appendJsonString(out, key);
        out.append(':');
        appendJsonString(out, value);
    }

    private static void appendIntField(StringBuilder out, String key, int value,
            boolean leadingComma) {
        if (leadingComma) {
            out.append(',');
        }
        appendJsonString(out, key);
        out.append(':').append(value);
    }

    private static void appendLongField(StringBuilder out, String key, long value,
            boolean leadingComma) {
        if (leadingComma) {
            out.append(',');
        }
        appendJsonString(out, key);
        out.append(':').append(value);
    }

    private static void appendBooleanField(StringBuilder out, String key, boolean value,
            boolean leadingComma) {
        if (leadingComma) {
            out.append(',');
        }
        appendJsonString(out, key);
        out.append(':').append(value);
    }

    private static void appendPrimitiveValue(StringBuilder out, Object value) {
        switch (value) {
            case null -> out.append("null");
            case Boolean flag -> out.append(flag);
            case Integer number -> out.append(number);
            case Long number -> out.append(number);
            case Double number -> out.append(Double.isFinite(number) ? number : "null");
            case Float number -> out.append(Float.isFinite(number) ? number : "null");
            default -> appendJsonString(out, value.toString());
        }
    }

    private static void appendJsonString(StringBuilder out, String value) {
        out.append('"');
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        out.append('"');
    }
}
