package org.open592.runtime.platform;

import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.open592.runtime.logging.ConsoleLogMode;
import org.open592.runtime.logging.LogConfig;
import org.open592.runtime.logging.LogContext;
import org.open592.runtime.logging.LogLevel;
import org.open592.runtime.logging.Logger;

/**
 * Clean-room replacement for removed {@code netscape.javascript.JSObject}, preserving revision 592
 * browser callbacks ({@code zap}, {@code unzap}, {@code loggedout}, {@code resizing},
 * {@code openjs}) and safe {@link Desktop#browse(URI)} external URL handling.
 */
public final class HostBrowserBridge {

    /** Listener receiving normalized revision 592 host browser bridge callbacks. */
    public interface Listener {

        /**
         * Invoked when the client dispatches {@code zap} ({@code true}) or {@code unzap}
         * ({@code false}) to update membership and advert layout state.
         *
         * @param member {@code true} for member mode ({@code zap}), {@code false} for free mode
         */
        default void onMemberStatusChanged(boolean member) {
        }

        /** Invoked when the client dispatches {@code loggedout}. */
        default void onLoggedOut() {
        }

        /**
         * Invoked when the client dispatches {@code resizing} with an integer display mode.
         *
         * @param resizeMode requested resize mode identifier
         */
        default void onResizeModeChanged(int resizeMode) {
        }

        /**
         * Invoked when an external HTTP/HTTPS URL open request is approved.
         *
         * @param uri validated destination URI
         * @param target logical browser frame target name
         */
        default void onOpenUrl(URI uri, String target) {
        }

        /**
         * Invoked for any non-standard JavaScript command name.
         *
         * @param command command identifier
         * @param args optional argument array
         * @return optional return object
         */
        default Object onCustomCall(String command, Object[] args) {
            return null;
        }

        /**
         * Invoked when the client calls {@link HostBrowserBridge#eval(String)}.
         *
         * @param script raw script string
         * @return optional evaluation result
         */
        default Object onEval(String script) {
            return null;
        }
    }

    /** Functional abstraction for opening validated external URIs. */
    @FunctionalInterface
    public interface UrlOpener {

        /**
         * Opens {@code uri} in the host desktop browser.
         *
         * @param uri validated HTTP or HTTPS destination URI
         * @throws IOException if launching the host browser fails
         */
        void browse(URI uri) throws IOException;
    }

    private static final Map<Object, HostBrowserBridge> WINDOW_BRIDGES = Collections
            .synchronizedMap(new WeakHashMap<>());
    private static final AtomicReference<HostBrowserBridge> DEFAULT_BRIDGE = new AtomicReference<>(
            new HostBrowserBridge(new Listener() {
            }, HostBrowserBridge::defaultDesktopBrowse, createFallbackLogger()));

    private final Listener listener;
    private final UrlOpener urlOpener;
    private final Logger logger;
    private volatile boolean member;
    private volatile int lastResizeMode;
    private final AtomicInteger loggedOutCount = new AtomicInteger();

    /**
     * Creates a browser bridge with custom listener, URL opener, and structured logger.
     *
     * @param listener callback listener
     * @param urlOpener external browser opener
     * @param logger structured logger
     */
    public HostBrowserBridge(Listener listener, UrlOpener urlOpener, Logger logger) {
        this.listener = Objects.requireNonNull(listener, "listener");
        this.urlOpener = Objects.requireNonNull(urlOpener, "urlOpener");
        this.logger = Objects.requireNonNull(logger, "logger").child("runtime.browser",
                LogContext.EMPTY);
    }

    /**
     * Creates a browser bridge using the default system desktop browser opener.
     *
     * @param listener callback listener
     * @param logger structured logger
     * @return configured browser bridge
     */
    public static HostBrowserBridge create(Listener listener, Logger logger) {
        return new HostBrowserBridge(listener, HostBrowserBridge::defaultDesktopBrowse, logger);
    }

    /**
     * Associates {@code bridge} with a specific hosted applet object so calls to
     * {@link #getWindow(Object)} resolve to it.
     *
     * @param applet hosted applet object
     * @param bridge browser bridge instance
     */
    public static void registerWindow(Object applet, HostBrowserBridge bridge) {
        Objects.requireNonNull(applet, "applet");
        Objects.requireNonNull(bridge, "bridge");
        WINDOW_BRIDGES.put(applet, bridge);
    }

    /**
     * Removes any bridge association registered for {@code applet}.
     *
     * @param applet hosted applet object
     */
    public static void unregisterWindow(Object applet) {
        if (applet != null) {
            WINDOW_BRIDGES.remove(applet);
        }
    }

    /**
     * Installs the fallback bridge returned when {@link #getWindow(Object)} receives an
     * unregistered or {@code null} applet handle.
     *
     * @param bridge default browser bridge
     */
    public static void setDefaultBridge(HostBrowserBridge bridge) {
        DEFAULT_BRIDGE.set(Objects.requireNonNull(bridge, "bridge"));
    }

    /**
     * Binary-compatible replacement for {@code JSObject.getWindow(Applet)} accepting any hosted
     * applet object.
     *
     * @param applet hosted applet handle, possibly {@code null}
     * @return associated {@link HostBrowserBridge} instance
     */
    public static HostBrowserBridge getWindow(Object applet) {
        if (applet != null) {
            HostBrowserBridge bound = WINDOW_BRIDGES.get(applet);
            if (bound != null) {
                return bound;
            }
        }
        return DEFAULT_BRIDGE.get();
    }

    /**
     * Handles a JavaScript host callback replacing {@code JSObject.call(String, Object[])}.
     *
     * @param command logical callback name ({@code zap}, {@code unzap}, {@code loggedout},
     *            {@code resizing}, {@code openjs}, or custom command)
     * @param args optional callback argument array
     * @return optional command result, typically {@code null}
     */
    public Object call(String command, Object[] args) {
        if (command == null) {
            return null;
        }
        int argCount = args != null ? args.length : 0;
        this.logger.info("browser.js.call", "Received host browser bridge call.",
                Map.of("command", command, "arg_count", argCount));

        return switch (command) {
            case "zap" -> {
                this.member = true;
                this.listener.onMemberStatusChanged(true);
                yield null;
            }
            case "unzap" -> {
                this.member = false;
                this.listener.onMemberStatusChanged(false);
                yield null;
            }
            case "loggedout" -> {
                this.loggedOutCount.incrementAndGet();
                this.listener.onLoggedOut();
                yield null;
            }
            case "resizing" -> {
                if (args != null && args.length > 0 && args[0] instanceof Number number) {
                    int mode = number.intValue();
                    this.lastResizeMode = mode;
                    this.listener.onResizeModeChanged(mode);
                }
                yield null;
            }
            case "openjs" -> {
                if (args != null && args.length > 0 && args[0] instanceof String rawUrl) {
                    try {
                        openExternalUrl(URI.create(rawUrl), "_blank");
                    } catch (IllegalArgumentException exception) {
                        this.logger.warn("browser.openjs.invalid_uri",
                                "Ignored malformed URI in openjs callback.", Map.of("url", rawUrl));
                    }
                }
                yield null;
            }
            default -> this.listener.onCustomCall(command, args);
        };
    }

    /**
     * Handles an inline script evaluation request replacing {@code JSObject.eval(String)}.
     *
     * @param script raw script text
     * @return listener result, defaulting to {@code null}
     */
    public Object eval(String script) {
        this.logger.info("browser.js.eval", "Received host browser bridge eval request.",
                Map.of("length", script != null ? script.length() : 0));
        return this.listener.onEval(script);
    }

    /**
     * Opens a validated HTTP or HTTPS destination URI using the configured {@link UrlOpener}.
     *
     * @param uri destination URI
     * @param target logical browser target name
     * @return {@code true} if the URL opener succeeded, {@code false} if blocked or unavailable
     */
    public boolean openExternalUrl(URI uri, String target) {
        Objects.requireNonNull(uri, "uri");
        String effectiveTarget = target != null ? target : "_blank";
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            this.logger.warn("browser.url.blocked",
                    "Blocked external URL with non-HTTP/HTTPS scheme.",
                    Map.of("scheme", scheme, "target", effectiveTarget));
            return false;
        }
        this.listener.onOpenUrl(uri, effectiveTarget);
        try {
            this.urlOpener.browse(uri);
            this.logger.info("browser.url.opened", "Opened external URL via host browser.",
                    Map.of("url", uri.toString(), "target", effectiveTarget));
            return true;
        } catch (IOException | UnsupportedOperationException exception) {
            this.logger.warn("browser.url.failed", "Unable to launch host browser for URL.",
                    Map.of("url", uri.toString(), "target", effectiveTarget, "reason",
                            exception.getMessage() != null ? exception.getMessage() : "unknown"));
            return false;
        }
    }

    /**
     * Reports whether membership mode is active from {@code zap}/{@code unzap} callbacks.
     *
     * @return {@code true} when {@code zap} is active
     */
    public boolean isMember() {
        return this.member;
    }

    /**
     * Returns the last resize mode reported by {@code resizing}.
     *
     * @return last resize mode integer
     */
    public int lastResizeMode() {
        return this.lastResizeMode;
    }

    /**
     * Returns how many times the {@code loggedout} callback has fired.
     *
     * @return logged-out invocation count
     */
    public int loggedOutCount() {
        return this.loggedOutCount.get();
    }

    private static void defaultDesktopBrowse(URI uri) throws IOException {
        if (GraphicsEnvironment.isHeadless() || !Desktop.isDesktopSupported()) {
            throw new UnsupportedOperationException("Desktop browse unavailable in headless mode.");
        }
        Desktop desktop = Desktop.getDesktop();
        if (!desktop.isSupported(Desktop.Action.BROWSE)) {
            throw new UnsupportedOperationException(
                    "Desktop.Action.BROWSE unsupported on this host.");
        }
        desktop.browse(uri);
    }

    private static Logger createFallbackLogger() {
        LogConfig config = new LogConfig("client", LogLevel.INFO, Map.of(), null,
                LogConfig.DEFAULT_MAX_BYTES, 0, ConsoleLogMode.OFF);
        return new Logger(config, "runtime", List.of(), LogContext.EMPTY,
                ProcessHandle.current().pid(), "localhost");
    }
}
