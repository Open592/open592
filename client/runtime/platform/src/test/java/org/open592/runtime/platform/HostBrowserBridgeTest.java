package org.open592.runtime.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.open592.runtime.logging.ConsoleLogMode;
import org.open592.runtime.logging.LogConfig;
import org.open592.runtime.logging.LogContext;
import org.open592.runtime.logging.LogLevel;
import org.open592.runtime.logging.Logger;
import org.open592.runtime.logging.MemorySink;

/** Unit tests for {@link HostBrowserBridge}. */
public final class HostBrowserBridgeTest {

    /** Verifies zap/unzap/loggedout/resizing/openjs callbacks and URL scheme validation. */
    @Test
    public void dispatches592CallbacksAndValidatesExternalUrls() {
        List<String> events = new ArrayList<>();
        List<URI> opened = new ArrayList<>();
        MemorySink sink = new MemorySink();
        LogConfig config = new LogConfig("client", LogLevel.INFO, Map.of(), null,
                LogConfig.DEFAULT_MAX_BYTES, 0, ConsoleLogMode.OFF);
        Logger logger = new Logger(config, "", List.of(sink), LogContext.EMPTY, 1L, "test-host");

        HostBrowserBridge bridge = new HostBrowserBridge(new HostBrowserBridge.Listener() {
            @Override
            public void onMemberStatusChanged(boolean member) {
                events.add("member:" + member);
            }

            @Override
            public void onLoggedOut() {
                events.add("loggedout");
            }

            @Override
            public void onResizeModeChanged(int resizeMode) {
                events.add("resize:" + resizeMode);
            }

            @Override
            public void onOpenUrl(URI uri, String target) {
                events.add("open:" + target + ":" + uri);
            }
        }, opened::add, logger);

        Object fakeApplet = new Object();
        HostBrowserBridge.registerWindow(fakeApplet, bridge);
        try {
            assertSame(bridge, HostBrowserBridge.getWindow(fakeApplet));

            assertNull(bridge.call("zap", null));
            assertTrue(bridge.isMember());
            assertNull(bridge.call("unzap", null));
            assertFalse(bridge.isMember());
            assertNull(bridge.call("loggedout", null));
            assertEquals(1, bridge.loggedOutCount());
            assertNull(bridge.call("resizing", new Object[]{2}));
            assertEquals(2, bridge.lastResizeMode());
            assertNull(bridge.call("openjs", new Object[]{"https://example.com/help"}));
            assertNull(bridge.eval("window.status='ok'"));

            assertTrue(bridge.openExternalUrl(URI.create("http://127.0.0.1:8000/"), "_top"));
            assertFalse(bridge.openExternalUrl(URI.create("file:///C:/Windows/win.ini"), "_top"));

            assertEquals(List.of("member:true", "member:false", "loggedout", "resize:2",
                    "open:_blank:https://example.com/help", "open:_top:http://127.0.0.1:8000/"),
                    events);
            assertEquals(List.of(URI.create("https://example.com/help"),
                    URI.create("http://127.0.0.1:8000/")), opened);
        } finally {
            HostBrowserBridge.unregisterWindow(fakeApplet);
        }
    }
}
