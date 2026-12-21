package org.open592.runtime.platform;

import java.net.URI;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Unified desktop client launch configuration and scoped host-origin allowlist policy for revision
 * 592 client startup.
 */
public final class ClientLaunchConfig {

    /** Preferred graphics renderer backend for the revision 592 client. */
    public enum GraphicsRenderer {
        /** Pure Java AWT software rasterizer requiring zero native graphics DLLs. */
        SAFE_MODE("safe"),
        /** Native software 3D renderer backed by {@code sw3d}. */
        SOFTWARE_NATIVE("sw3d"),
        /** Hardware OpenGL renderer backed by {@code jaggl}. */
        OPENGL("opengl");

        private final String id;

        GraphicsRenderer(String id) {
            this.id = id;
        }

        /**
         * Returns the canonical CLI/config identifier for this renderer.
         *
         * @return {@code "safe"}, {@code "sw3d"}, or {@code "opengl"}
         */
        public String id() {
            return this.id;
        }

        /**
         * Parses a case-insensitive renderer name.
         *
         * @param raw renderer name ({@code safe}, {@code sw3d}, {@code opengl})
         * @return parsed renderer preference
         */
        public static GraphicsRenderer parse(String raw) {
            Objects.requireNonNull(raw, "raw");
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "safe", "safe_mode", "safemode" -> SAFE_MODE;
                case "sw3d", "software", "software_native" -> SOFTWARE_NATIVE;
                case "opengl", "gl", "jaggl" -> OPENGL;
                default -> throw new IllegalArgumentException(
                        "Unsupported graphics renderer: '" + raw + "'.");
            };
        }
    }

    /** Environment variable accepting comma-separated extra allowed client hosts. */
    public static final String ALLOWED_HOSTS_ENV = "OPEN592_ALLOWED_HOSTS";

    /** Default development RSA-512 public exponent matching the local Open592 server. */
    public static final String DEFAULT_DEV_RSA_PUBLIC_EXPONENT = "65537";

    /** Default development RSA-512 modulus matching the local Open592 server. */
    public static final String DEFAULT_DEV_RSA_MODULUS = "8003762469704395919899150656418912080253822184898512926330998721051498434102699293640276422323422820193366841438285072378756229707037687787424195814514477";

    private static final Set<String> BUILTIN_ALLOWED_HOSTS = Set.of("127.0.0.1", "localhost", "::1",
            "[::1]", "jagex.com", "runescape.com", "stellardawn.com");

    private static final Set<String> REGISTERED_ALLOWED_HOSTS = new CopyOnWriteArraySet<>(
            BUILTIN_ALLOWED_HOSTS);

    static {
        addCommaSeparatedHosts(System.getenv(ALLOWED_HOSTS_ENV), REGISTERED_ALLOWED_HOSTS);
    }

    private final String gameHost;
    private final int gamePort;
    private final int js5Port;
    private final URI codebase;
    private final URI documentBase;
    private final int worldId;
    private final int language;
    private final int modeWhat;
    private final int modeWhere;
    private final boolean member;
    private final GraphicsRenderer renderer;
    private final Path nativeLibraryDir;
    private final int initialWidth;
    private final int initialHeight;
    private final String rsaPublicExponent;
    private final String rsaModulus;
    private final Set<String> allowedHosts;
    private final Map<String, String> extraParameters;

    private ClientLaunchConfig(Builder builder) {
        this.gameHost = builder.gameHost;
        this.gamePort = builder.gamePort;
        this.js5Port = builder.js5Port;
        this.codebase = builder.codebase;
        this.documentBase = builder.documentBase != null ? builder.documentBase : builder.codebase;
        this.worldId = builder.worldId;
        this.language = builder.language;
        this.modeWhat = builder.modeWhat;
        this.modeWhere = builder.modeWhere;
        this.member = builder.member;
        this.renderer = builder.renderer;
        this.nativeLibraryDir = builder.nativeLibraryDir;
        this.initialWidth = builder.initialWidth;
        this.initialHeight = builder.initialHeight;
        this.rsaPublicExponent = builder.rsaPublicExponent;
        this.rsaModulus = builder.rsaModulus;
        Set<String> hosts = new LinkedHashSet<>(BUILTIN_ALLOWED_HOSTS);
        hosts.addAll(builder.allowedHosts);
        if (this.gameHost != null && !this.gameHost.isBlank()) {
            hosts.add(this.gameHost.trim().toLowerCase(Locale.ROOT));
        }
        if (this.documentBase.getHost() != null && !this.documentBase.getHost().isBlank()) {
            hosts.add(this.documentBase.getHost().trim().toLowerCase(Locale.ROOT));
        }
        this.allowedHosts = Collections.unmodifiableSet(hosts);
        this.extraParameters = Collections
                .unmodifiableMap(new LinkedHashMap<>(builder.extraParams));
    }

    /**
     * Creates a new builder configured for local development ({@code 127.0.0.1:43594}, Safe Mode).
     *
     * @return fresh launch configuration builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Creates a default local development launch configuration.
     *
     * @return default launch configuration
     */
    public static ClientLaunchConfig localDefault() {
        return builder().build();
    }

    /**
     * Registers additional allowed hosts into the process-wide host-check policy consulted by
     * patched {@code client!o} host verification.
     *
     * @param hosts hostnames or domains to allow
     */
    public static void registerAllowedHosts(Collection<String> hosts) {
        Objects.requireNonNull(hosts, "hosts");
        for (String host : hosts) {
            if (host != null && !host.isBlank()) {
                REGISTERED_ALLOWED_HOSTS.add(host.trim().toLowerCase(Locale.ROOT));
            }
        }
    }

    /** Resets the process-wide allowed host set to built-in and environment defaults. */
    public static void resetAllowedHosts() {
        REGISTERED_ALLOWED_HOSTS.clear();
        REGISTERED_ALLOWED_HOSTS.addAll(BUILTIN_ALLOWED_HOSTS);
        addCommaSeparatedHosts(System.getenv(ALLOWED_HOSTS_ENV), REGISTERED_ALLOWED_HOSTS);
    }

    /**
     * Evaluates whether {@code host} is permitted under the process-wide client origin policy.
     *
     * @param host document-base hostname from {@code URL.getHost()}, possibly {@code null}
     * @return {@code true} when {@code host} matches an allowed origin or private loopback range
     */
    public static boolean isAllowedHost(String host) {
        return matchesAllowedHosts(host, REGISTERED_ALLOWED_HOSTS);
    }

    /**
     * Evaluates whether {@code host} is permitted under this launch configuration's host policy.
     *
     * @param host candidate hostname
     * @return {@code true} when allowed
     */
    public boolean allowsHost(String host) {
        return matchesAllowedHosts(host, this.allowedHosts);
    }

    /**
     * Returns the game server hostname or IP address.
     *
     * @return game host
     */
    public String gameHost() {
        return this.gameHost;
    }

    /**
     * Returns the game login/session TCP port.
     *
     * @return game TCP port
     */
    public int gamePort() {
        return this.gamePort;
    }

    /**
     * Returns the JS5 update/cache TCP port.
     *
     * @return JS5 TCP port
     */
    public int js5Port() {
        return this.js5Port;
    }

    /**
     * Returns the HTTP codebase URI supplied to the hosted client.
     *
     * @return codebase URI
     */
    public URI codebase() {
        return this.codebase;
    }

    /**
     * Returns the HTTP document base URI supplied to the hosted client.
     *
     * @return document base URI
     */
    public URI documentBase() {
        return this.documentBase;
    }

    /**
     * Returns the selected world ID.
     *
     * @return world ID
     */
    public int worldId() {
        return this.worldId;
    }

    /**
     * Returns the revision 592 language index ({@code 0}=English, {@code 1}=German,
     * {@code 2}=French, {@code 3}=Portuguese).
     *
     * @return language index
     */
    public int language() {
        return this.language;
    }

    /**
     * Returns the revision 592 {@code modewhat} identifier.
     *
     * @return modewhat value
     */
    public int modeWhat() {
        return this.modeWhat;
    }

    /**
     * Returns the revision 592 {@code modewhere} identifier.
     *
     * @return modewhere value
     */
    public int modeWhere() {
        return this.modeWhere;
    }

    /**
     * Reports whether membership flag {@code sitesettings_member} is enabled.
     *
     * @return {@code true} for member launch parameters
     */
    public boolean member() {
        return this.member;
    }

    /**
     * Returns the preferred graphics renderer backend.
     *
     * @return graphics renderer preference
     */
    public GraphicsRenderer renderer() {
        return this.renderer;
    }

    /**
     * Returns the optional directory containing compiled 64-bit native libraries.
     *
     * @return optional native library directory
     */
    public Optional<Path> nativeLibraryDir() {
        return Optional.ofNullable(this.nativeLibraryDir);
    }

    /**
     * Returns the initial logical client width in pixels.
     *
     * @return initial logical width
     */
    public int initialWidth() {
        return this.initialWidth;
    }

    /**
     * Returns the initial logical client height in pixels.
     *
     * @return initial logical height
     */
    public int initialHeight() {
        return this.initialHeight;
    }

    /**
     * Returns the optional decimal RSA public exponent used to patch revision 592 login encryption.
     *
     * @return optional decimal RSA public exponent string
     */
    public Optional<String> rsaPublicExponent() {
        return Optional.ofNullable(this.rsaPublicExponent);
    }

    /**
     * Returns the optional decimal RSA modulus used to patch revision 592 login encryption.
     *
     * @return optional decimal RSA modulus string
     */
    public Optional<String> rsaModulus() {
        return Optional.ofNullable(this.rsaModulus);
    }

    /**
     * Returns the unmodifiable set of allowed document-base hostnames for this configuration.
     *
     * @return allowed hostnames
     */
    public Set<String> allowedHosts() {
        return this.allowedHosts;
    }

    /**
     * Builds the complete revision 592 applet parameter map matching {@code jav_config.ws} keys.
     *
     * @return unmodifiable applet parameter map
     */
    public Map<String, String> toAppletParameters() {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("worldid", Integer.toString(this.worldId));
        params.put("modewhere", Integer.toString(this.modeWhere));
        params.put("modewhat", Integer.toString(this.modeWhat));
        params.put("lang", Integer.toString(this.language));
        params.put("objecttag", "0");
        params.put("js", "1");
        params.put("advert", "0");
        params.put("game", "0");
        params.put("affid", "0");
        params.put("quiturl", "");
        params.put("settings", "");
        params.put("country", "0");
        params.put("colourid", "0");
        params.put("cachesubdirid", "0");
        params.put("sitesettings_member", this.member ? "1" : "0");
        params.put("suppress_sha", "1");
        params.put("force64mb", "true");
        params.put("open592_renderer", this.renderer.id());
        params.put("open592_game_host", this.gameHost);
        params.put("open592_game_port", Integer.toString(this.gamePort));
        params.put("open592_js5_port", Integer.toString(this.js5Port));
        params.putAll(this.extraParameters);
        return Collections.unmodifiableMap(params);
    }

    private static boolean matchesAllowedHosts(String host, Set<String> allowed) {
        if (host == null) {
            return false;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return false;
        }
        if (allowed.contains(normalized)) {
            return true;
        }
        for (String entry : allowed) {
            if (normalized.endsWith("." + entry)) {
                return true;
            }
        }
        return isPrivate1921681Host(normalized);
    }

    private static boolean isPrivate1921681Host(String host) {
        if (!host.startsWith("192.168.1.") || host.length() <= "192.168.1.".length()) {
            return false;
        }
        for (int index = "192.168.1.".length(); index < host.length(); index++) {
            char ch = host.charAt(index);
            if (ch < '0' || ch > '9') {
                return false;
            }
        }
        return true;
    }

    private static void addCommaSeparatedHosts(String raw, Set<String> target) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        int position = 0;
        while (position <= raw.length()) {
            int comma = raw.indexOf(',', position);
            String token = comma < 0 ? raw.substring(position) : raw.substring(position, comma);
            String trimmed = token.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                target.add(trimmed);
            }
            if (comma < 0) {
                break;
            }
            position = comma + 1;
        }
    }

    /** Fluent builder for {@link ClientLaunchConfig}. */
    public static final class Builder {

        private String gameHost = "127.0.0.1";
        private int gamePort = 43594;
        private int js5Port = 43594;
        private URI codebase = URI.create("http://127.0.0.1:8000/");
        private URI documentBase;
        private int worldId = 14;
        private int language;
        private int modeWhat;
        private int modeWhere;
        private boolean member = true;
        private GraphicsRenderer renderer = GraphicsRenderer.SAFE_MODE;
        private Path nativeLibraryDir;
        private int initialWidth = 765;
        private int initialHeight = 503;
        private String rsaPublicExponent = DEFAULT_DEV_RSA_PUBLIC_EXPONENT;
        private String rsaModulus = DEFAULT_DEV_RSA_MODULUS;
        private final Set<String> allowedHosts = new LinkedHashSet<>();
        private final Map<String, String> extraParams = new LinkedHashMap<>();

        private Builder() {
        }

        /**
         * Sets the game server hostname or IP address.
         *
         * @param host game host
         * @return this builder
         */
        public Builder gameHost(String host) {
            this.gameHost = Objects.requireNonNull(host, "host").trim();
            return this;
        }

        /**
         * Sets the game login/session TCP port.
         *
         * @param port TCP port in {@code 1..65535}
         * @return this builder
         */
        public Builder gamePort(int port) {
            validatePort(port, "gamePort");
            this.gamePort = port;
            return this;
        }

        /**
         * Sets the JS5 cache TCP port.
         *
         * @param port TCP port in {@code 1..65535}
         * @return this builder
         */
        public Builder js5Port(int port) {
            validatePort(port, "js5Port");
            this.js5Port = port;
            return this;
        }

        /**
         * Sets the HTTP codebase URI.
         *
         * @param uri codebase URI
         * @return this builder
         */
        public Builder codebase(URI uri) {
            this.codebase = Objects.requireNonNull(uri, "uri");
            return this;
        }

        /**
         * Sets the HTTP document base URI (defaults to {@link #codebase(URI)}).
         *
         * @param uri document base URI
         * @return this builder
         */
        public Builder documentBase(URI uri) {
            this.documentBase = Objects.requireNonNull(uri, "uri");
            return this;
        }

        /**
         * Sets the target world ID.
         *
         * @param id positive world identifier
         * @return this builder
         */
        public Builder worldId(int id) {
            if (id <= 0) {
                throw new IllegalArgumentException("worldId must be positive.");
            }
            this.worldId = id;
            return this;
        }

        /**
         * Sets the revision 592 language index.
         *
         * @param lang language code ({@code 0..3})
         * @return this builder
         */
        public Builder language(int lang) {
            if (lang < 0 || lang > 3) {
                throw new IllegalArgumentException("language must be between 0 and 3.");
            }
            this.language = lang;
            return this;
        }

        /**
         * Sets the {@code modewhat} launch parameter.
         *
         * @param value modewhat value
         * @return this builder
         */
        public Builder modeWhat(int value) {
            this.modeWhat = value;
            return this;
        }

        /**
         * Sets the {@code modewhere} launch parameter.
         *
         * @param value modewhere value
         * @return this builder
         */
        public Builder modeWhere(int value) {
            this.modeWhere = value;
            return this;
        }

        /**
         * Configures the membership flag.
         *
         * @param isMember {@code true} for member mode
         * @return this builder
         */
        public Builder member(boolean isMember) {
            this.member = isMember;
            return this;
        }

        /**
         * Sets the preferred graphics renderer backend.
         *
         * @param preferredRenderer graphics renderer preference
         * @return this builder
         */
        public Builder renderer(GraphicsRenderer preferredRenderer) {
            this.renderer = Objects.requireNonNull(preferredRenderer, "preferredRenderer");
            return this;
        }

        /**
         * Sets the directory containing native shared libraries.
         *
         * @param directory native library directory, or {@code null}
         * @return this builder
         */
        public Builder nativeLibraryDir(Path directory) {
            this.nativeLibraryDir = directory;
            return this;
        }

        /**
         * Sets the initial logical window size.
         *
         * @param width positive width in pixels
         * @param height positive height in pixels
         * @return this builder
         */
        public Builder initialSize(int width, int height) {
            if (width <= 0 || height <= 0) {
                throw new IllegalArgumentException("Window dimensions must be positive.");
            }
            this.initialWidth = width;
            this.initialHeight = height;
            return this;
        }

        /**
         * Sets the decimal RSA public exponent patched into the client login block.
         *
         * @param decimalExponent decimal RSA public exponent string, or {@code null} to keep the
         *            original constant
         * @return this builder
         */
        public Builder rsaPublicExponent(String decimalExponent) {
            this.rsaPublicExponent = normalizeDecimalString(decimalExponent, "rsaPublicExponent");
            return this;
        }

        /**
         * Sets the decimal RSA modulus patched into the client login block.
         *
         * @param decimalModulus decimal RSA modulus string, or {@code null} to keep the original
         *            constant
         * @return this builder
         */
        public Builder rsaModulus(String decimalModulus) {
            this.rsaModulus = normalizeDecimalString(decimalModulus, "rsaModulus");
            return this;
        }

        /**
         * Disables RSA key patching so the original 2010 client key constants remain unchanged.
         *
         * @return this builder
         */
        public Builder preserveOriginalRsaKey() {
            this.rsaPublicExponent = null;
            this.rsaModulus = null;
            return this;
        }

        /**
         * Adds a hostname or domain to this configuration's allowed host policy.
         *
         * @param host hostname or domain
         * @return this builder
         */
        public Builder allowHost(String host) {
            Objects.requireNonNull(host, "host");
            String trimmed = host.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                this.allowedHosts.add(trimmed);
            }
            return this;
        }

        /**
         * Adds or overrides an individual applet parameter.
         *
         * @param key parameter name
         * @param value parameter value
         * @return this builder
         */
        public Builder extraParameter(String key, String value) {
            this.extraParams.put(Objects.requireNonNull(key, "key"), value);
            return this;
        }

        /**
         * Builds the immutable {@link ClientLaunchConfig}.
         *
         * @return launch configuration
         */
        public ClientLaunchConfig build() {
            return new ClientLaunchConfig(this);
        }

        private static void validatePort(int port, String name) {
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException(name + " must be in range 1..65535: " + port);
            }
        }

        private static String normalizeDecimalString(String value, String name) {
            if (value == null) {
                return null;
            }
            String trimmed = value.trim();
            if (trimmed.isEmpty()) {
                throw new IllegalArgumentException(name + " must not be blank.");
            }
            for (int index = 0; index < trimmed.length(); index++) {
                char ch = trimmed.charAt(index);
                if (ch < '0' || ch > '9') {
                    throw new IllegalArgumentException(name + " must contain only base-10 digits.");
                }
            }
            return trimmed;
        }
    }
}
