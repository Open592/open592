package org.open592.runtime.platform;

import java.util.Locale;
import java.util.Objects;

/**
 * Normalized host operating system, CPU architecture, and JDK runtime model replacing legacy 592
 * OS/architecture string sniffing and numeric platform tables.
 */
public final class HostPlatform {

    /** Supported desktop operating system families. */
    public enum OperatingSystem {
        /** Microsoft Windows (64-bit). */
        WINDOWS("windows", "", ".dll"),
        /** Linux desktop environments (64-bit). */
        LINUX("linux", "lib", ".so"),
        /** Apple macOS (64-bit). */
        MACOS("macos", "lib", ".dylib");

        private final String id;
        private final String libraryPrefix;
        private final String libraryExtension;

        OperatingSystem(String id, String libraryPrefix, String libraryExtension) {
            this.id = id;
            this.libraryPrefix = libraryPrefix;
            this.libraryExtension = libraryExtension;
        }

        /**
         * Returns the canonical lowercase identifier for this operating system family.
         *
         * @return {@code "windows"}, {@code "linux"}, or {@code "macos"}
         */
        public String id() {
            return this.id;
        }

        /**
         * Returns the platform native shared library filename prefix.
         *
         * @return {@code ""} on Windows or {@code "lib"} on Linux and macOS
         */
        public String libraryPrefix() {
            return this.libraryPrefix;
        }

        /**
         * Returns the platform native shared library filename extension including leading dot.
         *
         * @return {@code ".dll"}, {@code ".so"}, or {@code ".dylib"}
         */
        public String libraryExtension() {
            return this.libraryExtension;
        }
    }

    /** Supported 64-bit JVM process CPU architectures. */
    public enum Architecture {
        /** 64-bit x86 ({@code amd64} / {@code x86_64}). */
        X86_64("x86_64"),
        /** 64-bit ARM ({@code aarch64} / {@code arm64}). */
        AARCH64("aarch64");

        private final String id;

        Architecture(String id) {
            this.id = id;
        }

        /**
         * Returns the canonical lowercase architecture identifier.
         *
         * @return {@code "x86_64"} or {@code "aarch64"}
         */
        public String id() {
            return this.id;
        }
    }

    private final OperatingSystem os;
    private final Architecture architecture;
    private final String rawOsName;
    private final String rawOsArch;
    private final String osVersion;
    private final int javaFeatureVersion;

    private HostPlatform(OperatingSystem os, Architecture architecture, String rawOsName,
            String rawOsArch, String osVersion, int javaFeatureVersion) {
        this.os = Objects.requireNonNull(os, "os");
        this.architecture = Objects.requireNonNull(architecture, "architecture");
        this.rawOsName = Objects.requireNonNull(rawOsName, "rawOsName");
        this.rawOsArch = Objects.requireNonNull(rawOsArch, "rawOsArch");
        this.osVersion = Objects.requireNonNull(osVersion, "osVersion");
        this.javaFeatureVersion = javaFeatureVersion;
    }

    /**
     * Detects and normalizes the current host platform from JVM system properties.
     *
     * @return detected {@link HostPlatform}
     * @throws UnsupportedOperationException if the current OS or CPU architecture is unsupported
     */
    public static HostPlatform detect() {
        return parse(System.getProperty("os.name", ""), System.getProperty("os.arch", ""),
                System.getProperty("os.version", ""), Runtime.version().feature());
    }

    /**
     * Parses raw OS name, CPU architecture, OS version, and Java feature version into a normalized
     * {@link HostPlatform} using {@link Locale#ROOT}.
     *
     * @param osName raw {@code os.name} property value
     * @param osArch raw {@code os.arch} property value
     * @param osVersion raw {@code os.version} property value
     * @param javaFeatureVersion major Java feature version (for example {@code 27})
     * @return normalized host platform descriptor
     * @throws UnsupportedOperationException if {@code osName} or {@code osArch} is not a supported
     *             64-bit target
     */
    public static HostPlatform parse(String osName, String osArch, String osVersion,
            int javaFeatureVersion) {
        Objects.requireNonNull(osName, "osName");
        Objects.requireNonNull(osArch, "osArch");
        String safeVersion = osVersion != null ? osVersion : "";
        OperatingSystem parsedOs = normalizeOs(osName);
        Architecture parsedArch = normalizeArch(osArch);
        return new HostPlatform(parsedOs, parsedArch, osName, osArch, safeVersion,
                javaFeatureVersion);
    }

    /**
     * Evaluates whether a {@code java.version} string represents Java 1.5 or newer, handling both
     * legacy {@code 1.x} strings and modern JEP 223 strings such as {@code 27.0.1.1}.
     *
     * @param versionString raw Java version string, possibly {@code null}
     * @return {@code true} when the version is Java 1.5 or newer
     */
    public static boolean isModernJavaVersion(String versionString) {
        if (versionString == null) {
            return false;
        }
        String trimmed = versionString.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        if (trimmed.startsWith("1.")) {
            int minor = parseLeadingUnsignedInt(trimmed, 2);
            return minor >= 5;
        }
        int major = parseLeadingUnsignedInt(trimmed, 0);
        return major >= 5;
    }

    /**
     * Returns the normalized operating system family.
     *
     * @return operating system family
     */
    public OperatingSystem os() {
        return this.os;
    }

    /**
     * Returns the normalized 64-bit CPU architecture.
     *
     * @return CPU architecture
     */
    public Architecture architecture() {
        return this.architecture;
    }

    /**
     * Returns the original unnormalized {@code os.name} value.
     *
     * @return raw OS name
     */
    public String rawOsName() {
        return this.rawOsName;
    }

    /**
     * Returns the original unnormalized {@code os.arch} value.
     *
     * @return raw CPU architecture string
     */
    public String rawOsArch() {
        return this.rawOsArch;
    }

    /**
     * Returns the reported operating system version string.
     *
     * @return OS version string
     */
    public String osVersion() {
        return this.osVersion;
    }

    /**
     * Returns the major Java feature version reported for this platform.
     *
     * @return Java feature version
     */
    public int javaFeatureVersion() {
        return this.javaFeatureVersion;
    }

    /**
     * Reports whether the Java runtime feature version is modern ({@code >= 5}).
     *
     * @return {@code true} when Java 5 or newer
     */
    public boolean isModernJava() {
        return this.javaFeatureVersion >= 5;
    }

    /**
     * Returns the canonical target key in {@code <os>-<arch>} form (for example
     * {@code "windows-x86_64"} or {@code "macos-aarch64"}).
     *
     * @return canonical target key
     */
    public String targetKey() {
        return this.os.id() + "-" + this.architecture.id();
    }

    /**
     * Returns the shared library filename prefix for this platform.
     *
     * @return {@code ""} on Windows or {@code "lib"} on Linux and macOS
     */
    public String sharedLibraryPrefix() {
        return this.os.libraryPrefix();
    }

    /**
     * Returns the shared library filename extension for this platform.
     *
     * @return {@code ".dll"}, {@code ".so"}, or {@code ".dylib"}
     */
    public String sharedLibraryExtension() {
        return this.os.libraryExtension();
    }

    /**
     * Maps a logical native library name (such as {@code "jaggl"} or {@code "jagmisc"}) to the
     * platform-native shared library filename (such as {@code "jaggl.dll"}, {@code "libjaggl.so"},
     * or {@code "libjaggl.dylib"}).
     *
     * @param baseName logical library name without prefix or extension
     * @return mapped platform shared library filename
     */
    public String mapLibraryFilename(String baseName) {
        Objects.requireNonNull(baseName, "baseName");
        String trimmed = baseName.trim();
        if (trimmed.isEmpty() || trimmed.contains("/") || trimmed.contains("\\")
                || trimmed.contains("..")) {
            throw new IllegalArgumentException("Invalid native library base name: " + baseName);
        }
        return this.os.libraryPrefix() + trimmed + this.os.libraryExtension();
    }

    /** {@inheritDoc} */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof HostPlatform that)) {
            return false;
        }
        return this.os == that.os && this.architecture == that.architecture
                && this.javaFeatureVersion == that.javaFeatureVersion
                && this.rawOsName.equals(that.rawOsName) && this.rawOsArch.equals(that.rawOsArch)
                && this.osVersion.equals(that.osVersion);
    }

    /** {@inheritDoc} */
    @Override
    public int hashCode() {
        return Objects.hash(this.os, this.architecture, this.rawOsName, this.rawOsArch,
                this.osVersion, this.javaFeatureVersion);
    }

    /** {@inheritDoc} */
    @Override
    public String toString() {
        return targetKey() + " (java=" + this.javaFeatureVersion + ")";
    }

    private static OperatingSystem normalizeOs(String osName) {
        String normalized = osName.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("win")) {
            return OperatingSystem.WINDOWS;
        }
        if (normalized.startsWith("mac") || normalized.contains("darwin")
                || normalized.contains("osx")) {
            return OperatingSystem.MACOS;
        }
        if (normalized.startsWith("linux") || normalized.contains("nix")
                || normalized.contains("nux")) {
            return OperatingSystem.LINUX;
        }
        throw new UnsupportedOperationException("Unsupported operating system: '" + osName + "'.");
    }

    private static Architecture normalizeArch(String osArch) {
        String normalized = osArch.trim().toLowerCase(Locale.ROOT);
        if ("amd64".equals(normalized) || "x86_64".equals(normalized) || "x64".equals(normalized)) {
            return Architecture.X86_64;
        }
        if ("aarch64".equals(normalized) || "arm64".equals(normalized)) {
            return Architecture.AARCH64;
        }
        throw new UnsupportedOperationException("Unsupported CPU architecture: '" + osArch
                + "'. Open592 requires a 64-bit x86_64 or aarch64 JVM.");
    }

    private static int parseLeadingUnsignedInt(String text, int startIndex) {
        int value = 0;
        boolean foundDigit = false;
        for (int index = startIndex; index < text.length(); index++) {
            char ch = text.charAt(index);
            if (ch < '0' || ch > '9') {
                break;
            }
            foundDigit = true;
            value = value * 10 + (ch - '0');
            if (value > 10000) {
                return value;
            }
        }
        return foundDigit ? value : -1;
    }
}
