package org.open592.pipeline.model;

/**
 * Single JNI ABI protection violation detected by {@link NativeAbiGuard}.
 *
 * @param library component library where the violation occurred
 * @param className JVM internal class name
 * @param member member signature or field description, or {@code ""} for class-level violations
 * @param message detailed violation description
 */
public record NativeAbiViolation(String library, String className, String member, String message) {
}
