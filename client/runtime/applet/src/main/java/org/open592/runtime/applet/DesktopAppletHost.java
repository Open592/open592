package org.open592.runtime.applet;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.Frame;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsEnvironment;
import java.awt.Insets;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.AffineTransform;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Clean-room JDK 27 AWT desktop container implementing {@link CompatAppletStub} and
 * {@link CompatAppletContext} with HiDPI logical sizing, deterministic lifecycle ordering, and
 * structured telemetry hooks.
 */
public final class DesktopAppletHost
        implements
            CompatAppletStub,
            CompatAppletContext,
            AutoCloseable {

    /** Default logical width matching the revision 592 fixed client surface. */
    public static final int DEFAULT_WIDTH = 765;

    /** Default logical height matching the revision 592 fixed client surface. */
    public static final int DEFAULT_HEIGHT = 503;

    /** Lifecycle phase of a {@link DesktopAppletHost} session. */
    public enum LifecycleState {
        /** Host created and awaiting an attached applet. */
        CREATED,
        /** Applet attached and {@link CompatApplet#init()} completed. */
        INITIALIZED,
        /** Hosted applet started and active. */
        STARTED,
        /** Hosted applet stopped prior to teardown. */
        STOPPED,
        /** Hosted applet destroyed and native AWT frame disposed. */
        DESTROYED
    }

    private final String title;
    private final URL codeBase;
    private final URL documentBase;
    private final Map<String, String> parameters;
    private final int minWidth;
    private final int minHeight;
    private final boolean resizable;
    private final HostEventSink eventSink;
    private final DocumentNavigationHandler navigationHandler;
    private final Runnable onCloseCallback;

    private final Object lifecycleLock = new Object();
    private LifecycleState state = LifecycleState.CREATED;
    private volatile boolean active;
    private volatile int logicalWidth;
    private volatile int logicalHeight;
    private volatile String lastStatus = "";
    private CompatApplet hostedApplet;
    private Frame frame;

    private DesktopAppletHost(Builder builder) {
        this.title = builder.title;
        this.codeBase = builder.codeBase;
        this.documentBase = builder.documentBase;
        this.parameters = Collections.unmodifiableMap(new LinkedHashMap<>(builder.parameters));
        this.logicalWidth = builder.width;
        this.logicalHeight = builder.height;
        this.minWidth = builder.minWidth;
        this.minHeight = builder.minHeight;
        this.resizable = builder.resizable;
        this.eventSink = builder.eventSink;
        this.navigationHandler = builder.navigationHandler != null
                ? builder.navigationHandler
                : this::openWithSystemDesktop;
        this.onCloseCallback = builder.onCloseCallback;
    }

    /**
     * Creates a new builder initialized with sensible revision 592 desktop defaults.
     *
     * @return fresh host builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Attaches {@code applet} to this host by registering this host as its
     * {@link CompatAppletStub}.
     *
     * @param applet revision 592 compatibility applet instance
     */
    public void attach(CompatApplet applet) {
        Objects.requireNonNull(applet, "applet");
        synchronized (this.lifecycleLock) {
            if (this.state == LifecycleState.DESTROYED) {
                throw new IllegalStateException("Cannot attach applet to a destroyed host.");
            }
            this.hostedApplet = applet;
            applet.setStub(this);
            applet.setSize(this.logicalWidth, this.logicalHeight);
        }
        emitInfo("host.applet.attached", "Attached CompatApplet to desktop host.",
                Map.of("applet_class", applet.getClass().getName(), "width", this.logicalWidth,
                        "height", this.logicalHeight));
    }

    /**
     * Launches {@code applet} inside a visible AWT {@link Frame} when a display is available,
     * applying HiDPI logical sizing and executing {@code init()} followed by {@code start()}.
     *
     * @param applet revision 592 compatibility applet instance
     */
    public void launch(CompatApplet applet) {
        attach(applet);
        if (!GraphicsEnvironment.isHeadless()) {
            createAndShowFrame(applet);
        } else {
            emitInfo("host.window.headless",
                    "Graphics environment is headless; starting applet without an AWT Frame.",
                    Map.of("width", this.logicalWidth, "height", this.logicalHeight));
        }
        startLifecycle();
    }

    /**
     * Executes the {@code init()} and {@code start()} lifecycle transitions for the attached applet
     * without requiring a visible frame.
     */
    public void startLifecycle() {
        CompatApplet applet;
        boolean runInit = false;
        boolean runStart = false;
        synchronized (this.lifecycleLock) {
            if (this.hostedApplet == null) {
                throw new IllegalStateException("No CompatApplet attached to DesktopAppletHost.");
            }
            if (this.state == LifecycleState.DESTROYED) {
                throw new IllegalStateException("DesktopAppletHost has already been destroyed.");
            }
            applet = this.hostedApplet;
            if (this.state == LifecycleState.CREATED) {
                runInit = true;
                this.state = LifecycleState.INITIALIZED;
            }
            if (this.state == LifecycleState.INITIALIZED || this.state == LifecycleState.STOPPED) {
                runStart = true;
                this.state = LifecycleState.STARTED;
                this.active = true;
            }
        }
        if (runInit) {
            emitInfo("host.applet.init", "Invoking CompatApplet.init().",
                    Map.of("applet_class", applet.getClass().getName()));
            applet.init();
        }
        if (runStart) {
            emitInfo("host.applet.start", "Invoking CompatApplet.start().",
                    Map.of("applet_class", applet.getClass().getName()));
            applet.start();
        }
    }

    /** Stops the hosted applet while keeping the host attachable for restart or destruction. */
    public void stopLifecycle() {
        CompatApplet applet;
        synchronized (this.lifecycleLock) {
            if (this.state != LifecycleState.STARTED || this.hostedApplet == null) {
                return;
            }
            this.active = false;
            this.state = LifecycleState.STOPPED;
            applet = this.hostedApplet;
        }
        emitInfo("host.applet.stop", "Invoking CompatApplet.stop().",
                Map.of("applet_class", applet.getClass().getName()));
        applet.stop();
    }

    /**
     * Stops and destroys the hosted applet and disposes the underlying AWT frame idempotently.
     */
    @Override
    public void close() {
        CompatApplet applet;
        Frame currentFrame;
        boolean needsStop;
        synchronized (this.lifecycleLock) {
            if (this.state == LifecycleState.DESTROYED) {
                return;
            }
            needsStop = this.state == LifecycleState.STARTED;
            this.active = false;
            this.state = LifecycleState.DESTROYED;
            applet = this.hostedApplet;
            currentFrame = this.frame;
            this.frame = null;
        }

        if (currentFrame != null) {
            Runnable hideAction = () -> currentFrame.setVisible(false);
            if (EventQueue.isDispatchThread()) {
                hideAction.run();
            } else {
                EventQueue.invokeLater(hideAction);
            }
        }

        if (applet != null) {
            if (needsStop) {
                try {
                    emitInfo("host.applet.stop", "Stopping CompatApplet during host shutdown.",
                            Map.of("applet_class", applet.getClass().getName()));
                    applet.stop();
                } catch (RuntimeException exception) {
                    emitError("host.applet.stop_failed", "Error stopping CompatApplet.", exception,
                            Map.of("applet_class", applet.getClass().getName()));
                }
            }
            try {
                emitInfo("host.applet.destroy", "Destroying CompatApplet during host shutdown.",
                        Map.of("applet_class", applet.getClass().getName()));
                applet.destroy();
            } catch (RuntimeException exception) {
                emitError("host.applet.destroy_failed", "Error destroying CompatApplet.", exception,
                        Map.of("applet_class", applet.getClass().getName()));
            }
        }

        if (currentFrame != null) {
            Runnable disposeAction = () -> {
                if (applet != null) {
                    currentFrame.remove(applet);
                }
                currentFrame.dispose();
            };
            if (EventQueue.isDispatchThread()) {
                disposeAction.run();
            } else {
                EventQueue.invokeLater(disposeAction);
            }
            emitInfo("host.window.disposed", "Disposed desktop host AWT Frame.",
                    Map.of("title", this.title));
        }

        if (this.onCloseCallback != null) {
            this.onCloseCallback.run();
        }
    }

    /** {@inheritDoc} */
    @Override
    public boolean isActive() {
        return this.active;
    }

    /** {@inheritDoc} */
    @Override
    public URL getDocumentBase() {
        return this.documentBase;
    }

    /** {@inheritDoc} */
    @Override
    public URL getCodeBase() {
        return this.codeBase;
    }

    /** {@inheritDoc} */
    @Override
    public String getParameter(String name) {
        if (name == null) {
            return null;
        }
        return this.parameters.get(name);
    }

    /** {@inheritDoc} */
    @Override
    public CompatAppletContext getAppletContext() {
        return this;
    }

    /** {@inheritDoc} */
    @Override
    public void appletResize(int width, int height) {
        int clampedWidth = Math.max(this.minWidth, width);
        int clampedHeight = Math.max(this.minHeight, height);
        this.logicalWidth = clampedWidth;
        this.logicalHeight = clampedHeight;

        CompatApplet applet;
        Frame currentFrame;
        synchronized (this.lifecycleLock) {
            applet = this.hostedApplet;
            currentFrame = this.frame;
        }

        emitInfo("host.applet.resize", "Resized hosted applet logical surface.",
                Map.of("width", clampedWidth, "height", clampedHeight));

        if (currentFrame != null) {
            Runnable resizeTask = () -> {
                Insets insets = currentFrame.getInsets();
                currentFrame.setSize(clampedWidth + insets.left + insets.right,
                        clampedHeight + insets.top + insets.bottom);
                if (applet != null) {
                    applet.setSize(clampedWidth, clampedHeight);
                    applet.validate();
                }
            };
            if (EventQueue.isDispatchThread()) {
                resizeTask.run();
            } else {
                EventQueue.invokeLater(resizeTask);
            }
        } else if (applet != null) {
            applet.setSize(clampedWidth, clampedHeight);
        }
    }

    /** {@inheritDoc} */
    @Override
    public void showDocument(URL destination) {
        showDocument(destination, "_blank");
    }

    /** {@inheritDoc} */
    @Override
    public void showDocument(URL destination, String target) {
        if (destination == null) {
            return;
        }
        String effectiveTarget = target != null ? target : "_blank";
        emitInfo("host.browser.show_document", "Handling applet showDocument request.",
                Map.of("url", destination.toString(), "target", effectiveTarget));
        this.navigationHandler.openDocument(destination, effectiveTarget);
    }

    /** {@inheritDoc} */
    @Override
    public void showStatus(String status) {
        this.lastStatus = status != null ? status : "";
        emitDebug("host.applet.status", "Updated applet status line.",
                Map.of("status", this.lastStatus));
    }

    /** {@inheritDoc} */
    @Override
    public CompatApplet getApplet(String name) {
        synchronized (this.lifecycleLock) {
            if (this.hostedApplet == null) {
                return null;
            }
            if (name == null || name.isEmpty()
                    || name.equals(this.hostedApplet.getClass().getSimpleName())) {
                return this.hostedApplet;
            }
            return null;
        }
    }

    /** {@inheritDoc} */
    @Override
    public Enumeration<CompatApplet> getApplets() {
        synchronized (this.lifecycleLock) {
            if (this.hostedApplet == null) {
                return Collections.emptyEnumeration();
            }
            return Collections.enumeration(List.of(this.hostedApplet));
        }
    }

    /**
     * Returns the current logical surface dimensions in device-independent pixels.
     *
     * @return current logical dimensions
     */
    public Dimension currentLogicalSize() {
        return new Dimension(this.logicalWidth, this.logicalHeight);
    }

    /**
     * Returns the current lifecycle phase of this host.
     *
     * @return lifecycle state
     */
    public LifecycleState state() {
        synchronized (this.lifecycleLock) {
            return this.state;
        }
    }

    /**
     * Returns an unmodifiable snapshot of the configured launch parameters.
     *
     * @return parameter map
     */
    public Map<String, String> parameters() {
        return this.parameters;
    }

    /**
     * Returns the last status text published via {@link #showStatus(String)}.
     *
     * @return last status string
     */
    public String lastStatus() {
        return this.lastStatus;
    }

    /**
     * Returns the backing AWT frame when running in a graphical environment.
     *
     * @return optional AWT frame
     */
    public Optional<Frame> frame() {
        synchronized (this.lifecycleLock) {
            return Optional.ofNullable(this.frame);
        }
    }

    private void createAndShowFrame(CompatApplet applet) {
        Frame hostFrame = new Frame(this.title);
        hostFrame.setLayout(new BorderLayout());
        hostFrame.setBackground(Color.BLACK);
        hostFrame.setResizable(this.resizable);
        applet.setPreferredSize(new Dimension(this.logicalWidth, this.logicalHeight));
        hostFrame.add(applet, BorderLayout.CENTER);
        hostFrame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent event) {
                emitInfo("host.window.closing", "Window close requested by user.",
                        Map.of("title", DesktopAppletHost.this.title));
                hostFrame.setVisible(false);
                Thread shutdownThread = new Thread(DesktopAppletHost.this::close,
                        "open592-host-shutdown");
                shutdownThread.start();
            }
        });
        hostFrame.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent event) {
                Insets insets = hostFrame.getInsets();
                int contentWidth = Math.max(1, hostFrame.getWidth() - insets.left - insets.right);
                int contentHeight = Math.max(1, hostFrame.getHeight() - insets.top - insets.bottom);
                DesktopAppletHost.this.logicalWidth = contentWidth;
                DesktopAppletHost.this.logicalHeight = contentHeight;
                applet.setSize(contentWidth, contentHeight);
            }
        });

        hostFrame.pack();
        Insets insets = hostFrame.getInsets();
        hostFrame.setSize(this.logicalWidth + insets.left + insets.right,
                this.logicalHeight + insets.top + insets.bottom);
        hostFrame.setMinimumSize(new Dimension(this.minWidth + insets.left + insets.right,
                this.minHeight + insets.top + insets.bottom));
        hostFrame.setLocationRelativeTo(null);
        hostFrame.setVisible(true);

        double scaleX = 1.0;
        double scaleY = 1.0;
        GraphicsConfiguration configuration = hostFrame.getGraphicsConfiguration();
        if (configuration != null) {
            AffineTransform transform = configuration.getDefaultTransform();
            scaleX = transform.getScaleX();
            scaleY = transform.getScaleY();
        }

        synchronized (this.lifecycleLock) {
            this.frame = hostFrame;
        }

        emitInfo("host.window.opened", "Opened desktop host AWT Frame.",
                Map.of("title", this.title, "logical_width", this.logicalWidth, "logical_height",
                        this.logicalHeight, "hidpi_scale_x", scaleX, "hidpi_scale_y", scaleY));
    }

    private void openWithSystemDesktop(URL destination, String target) {
        String protocol = destination.getProtocol() != null
                ? destination.getProtocol().toLowerCase(Locale.ROOT)
                : "";
        if (!"http".equals(protocol) && !"https".equals(protocol)) {
            emitWarn("host.browser.blocked_scheme", "Blocked non-HTTP external navigation request.",
                    Map.of("url", destination.toString(), "target", target));
            return;
        }
        if (GraphicsEnvironment.isHeadless() || !Desktop.isDesktopSupported()) {
            emitWarn("host.browser.unavailable",
                    "Desktop browse action unavailable in current graphics environment.",
                    Map.of("url", destination.toString(), "target", target));
            return;
        }
        Desktop desktop = Desktop.getDesktop();
        if (!desktop.isSupported(Desktop.Action.BROWSE)) {
            emitWarn("host.browser.unsupported",
                    "Desktop browse action is unsupported on this platform.",
                    Map.of("url", destination.toString(), "target", target));
            return;
        }
        try {
            desktop.browse(destination.toURI());
        } catch (IOException | URISyntaxException exception) {
            emitError("host.browser.open_failed", "Failed to open external browser URL.", exception,
                    Map.of("url", destination.toString(), "target", target));
        }
    }

    private void emitDebug(String event, String message, Map<String, Object> fields) {
        this.eventSink.emit("debug", event, message, fields, null);
    }

    private void emitInfo(String event, String message, Map<String, Object> fields) {
        this.eventSink.emit("info", event, message, fields, null);
    }

    private void emitWarn(String event, String message, Map<String, Object> fields) {
        this.eventSink.emit("warn", event, message, fields, null);
    }

    private void emitError(String event, String message, Throwable error,
            Map<String, Object> fields) {
        this.eventSink.emit("error", event, message, fields, error);
    }

    private static URL defaultLocalUrl() {
        try {
            return URI.create("http://127.0.0.1:8000/").toURL();
        } catch (MalformedURLException exception) {
            throw new IllegalStateException("Invalid default codebase URL.", exception);
        }
    }

    /** Fluent builder for {@link DesktopAppletHost}. */
    public static final class Builder {

        private String title = "RuneScape";
        private URL codeBase = defaultLocalUrl();
        private URL documentBase = defaultLocalUrl();
        private final Map<String, String> parameters = new LinkedHashMap<>();
        private int width = DEFAULT_WIDTH;
        private int height = DEFAULT_HEIGHT;
        private int minWidth = DEFAULT_WIDTH;
        private int minHeight = DEFAULT_HEIGHT;
        private boolean resizable = true;
        private HostEventSink eventSink = HostEventSink.NO_OP;
        private DocumentNavigationHandler navigationHandler;
        private Runnable onCloseCallback;

        private Builder() {
        }

        /**
         * Sets the host window title.
         *
         * @param windowTitle title shown in the desktop frame
         * @return this builder
         */
        public Builder title(String windowTitle) {
            this.title = Objects.requireNonNull(windowTitle, "windowTitle");
            return this;
        }

        /**
         * Sets the applet code base URL.
         *
         * @param url code base URL
         * @return this builder
         */
        public Builder codeBase(URL url) {
            this.codeBase = Objects.requireNonNull(url, "url");
            return this;
        }

        /**
         * Sets the applet code base from a URI.
         *
         * @param uri code base URI
         * @return this builder
         */
        public Builder codeBase(URI uri) {
            Objects.requireNonNull(uri, "uri");
            try {
                this.codeBase = uri.toURL();
            } catch (MalformedURLException exception) {
                throw new IllegalArgumentException("Invalid codeBase URI: " + uri, exception);
            }
            return this;
        }

        /**
         * Sets the applet document base URL.
         *
         * @param url document base URL
         * @return this builder
         */
        public Builder documentBase(URL url) {
            this.documentBase = Objects.requireNonNull(url, "url");
            return this;
        }

        /**
         * Sets the applet document base from a URI.
         *
         * @param uri document base URI
         * @return this builder
         */
        public Builder documentBase(URI uri) {
            Objects.requireNonNull(uri, "uri");
            try {
                this.documentBase = uri.toURL();
            } catch (MalformedURLException exception) {
                throw new IllegalArgumentException("Invalid documentBase URI: " + uri, exception);
            }
            return this;
        }

        /**
         * Adds or replaces a single launch parameter.
         *
         * @param key parameter name
         * @param value parameter value
         * @return this builder
         */
        public Builder parameter(String key, String value) {
            Objects.requireNonNull(key, "key");
            this.parameters.put(key, value);
            return this;
        }

        /**
         * Merges a map of launch parameters.
         *
         * @param params parameter entries to merge
         * @return this builder
         */
        public Builder parameters(Map<String, String> params) {
            Objects.requireNonNull(params, "params");
            this.parameters.putAll(params);
            return this;
        }

        /**
         * Sets the initial logical content size in device-independent pixels.
         *
         * @param logicalWidth positive width in pixels
         * @param logicalHeight positive height in pixels
         * @return this builder
         */
        public Builder initialSize(int logicalWidth, int logicalHeight) {
            if (logicalWidth <= 0 || logicalHeight <= 0) {
                throw new IllegalArgumentException("Logical dimensions must be positive.");
            }
            this.width = logicalWidth;
            this.height = logicalHeight;
            return this;
        }

        /**
         * Sets the minimum logical content size enforced during resizes.
         *
         * @param minimumWidth positive minimum width in pixels
         * @param minimumHeight positive minimum height in pixels
         * @return this builder
         */
        public Builder minimumSize(int minimumWidth, int minimumHeight) {
            if (minimumWidth <= 0 || minimumHeight <= 0) {
                throw new IllegalArgumentException("Minimum dimensions must be positive.");
            }
            this.minWidth = minimumWidth;
            this.minHeight = minimumHeight;
            return this;
        }

        /**
         * Controls whether the desktop window may be resized by the user.
         *
         * @param allowResize {@code true} to allow user resizing
         * @return this builder
         */
        public Builder resizable(boolean allowResize) {
            this.resizable = allowResize;
            return this;
        }

        /**
         * Attaches a structured event sink for lifecycle and browser diagnostics.
         *
         * @param sink event observer
         * @return this builder
         */
        public Builder eventSink(HostEventSink sink) {
            this.eventSink = Objects.requireNonNull(sink, "sink");
            return this;
        }

        /**
         * Supplies a custom handler for {@link CompatAppletContext#showDocument(URL, String)}.
         *
         * @param handler document navigation handler
         * @return this builder
         */
        public Builder navigationHandler(DocumentNavigationHandler handler) {
            this.navigationHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /**
         * Registers a callback invoked after the host completes shutdown.
         *
         * @param callback shutdown completion callback
         * @return this builder
         */
        public Builder onClose(Runnable callback) {
            this.onCloseCallback = Objects.requireNonNull(callback, "callback");
            return this;
        }

        /**
         * Builds the configured {@link DesktopAppletHost}.
         *
         * @return configured host instance
         */
        public DesktopAppletHost build() {
            return new DesktopAppletHost(this);
        }
    }
}
