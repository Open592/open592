package org.open592.runtime.logging;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Objects;

/**
 * Structured error detail serialized inside a {@link LogRecord}.
 *
 * @param type exception class or domain error identifier
 * @param message human-readable error message
 * @param code optional machine-readable error code
 * @param stack optional formatted stack trace
 */
public record LogError(String type, String message, String code, String stack) {

    /**
     * Converts a Java {@link Throwable} into a structured {@link LogError}.
     *
     * @param throwable thrown error or exception
     * @return structured error payload
     */
    public static LogError fromThrowable(Throwable throwable) {
        Objects.requireNonNull(throwable, "throwable");
        StringWriter writer = new StringWriter();
        throwable.printStackTrace(new PrintWriter(writer));
        String message = throwable.getMessage() != null ? throwable.getMessage() : "";
        return new LogError(throwable.getClass().getName(), message, null, writer.toString());
    }
}
