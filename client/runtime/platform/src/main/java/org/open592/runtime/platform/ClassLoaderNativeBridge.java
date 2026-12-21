package org.open592.runtime.platform;

import java.util.Objects;

/**
 * Isolated class-loader helper whose {@link #load(String)} method invokes
 * {@link System#load(String)} so native libraries register against the {@link ClassLoader} that
 * defines this class.
 */
public final class ClassLoaderNativeBridge {

    private ClassLoaderNativeBridge() {
    }

    /**
     * Loads the native shared library at {@code absolutePath} into the defining class loader of
     * this bridge class.
     *
     * @param absolutePath absolute filesystem path to the verified native shared library
     */
    @SuppressWarnings("restricted")
    public static void load(String absolutePath) {
        System.load(Objects.requireNonNull(absolutePath, "absolutePath"));
    }
}
