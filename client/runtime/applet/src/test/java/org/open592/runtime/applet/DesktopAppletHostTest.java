package org.open592.runtime.applet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Dimension;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link CompatApplet} and {@link DesktopAppletHost}. */
public final class DesktopAppletHostTest {

    /** Verifies lifecycle ordering, parameter delegation, resize clamping, and navigation hooks. */
    @Test
    public void hostManagesLifecycleParametersResizeAndNavigation() throws Exception {
        List<String> calls = new ArrayList<>();
        List<String> events = new ArrayList<>();
        List<String> navigated = new ArrayList<>();
        AtomicBoolean closed = new AtomicBoolean(false);

        CompatApplet applet = new CompatApplet() {
            @Override
            public void init() {
                calls.add("init");
            }

            @Override
            public void start() {
                calls.add("start");
            }

            @Override
            public void stop() {
                calls.add("stop");
            }

            @Override
            public void destroy() {
                calls.add("destroy");
            }
        };

        URI baseUri = URI.create("http://127.0.0.1:8000/");
        DesktopAppletHost host = DesktopAppletHost.builder().title("Open592 Test").codeBase(baseUri)
                .documentBase(baseUri).parameters(Map.of("worldid", "14", "lang", "0"))
                .initialSize(1024, 768).minimumSize(765, 503)
                .eventSink((level, event, message, fields, error) -> events.add(event))
                .navigationHandler((url, target) -> navigated.add(target + ":" + url))
                .onClose(() -> closed.set(true)).build();
        try {
            host.attach(applet);
            assertEquals("14", applet.getParameter("worldid"));
            assertEquals("0", applet.getParameter("lang"));
            assertNull(applet.getParameter("missing"));
            assertEquals(baseUri.toURL(), applet.getCodeBase());
            assertEquals(baseUri.toURL(), applet.getDocumentBase());
            assertSame(host, applet.getAppletContext());
            assertFalse(applet.isActive());

            host.startLifecycle();
            assertTrue(applet.isActive());
            assertEquals(DesktopAppletHost.LifecycleState.STARTED, host.state());
            assertEquals(List.of("init", "start"), calls);

            host.appletResize(400, 300);
            assertEquals(new Dimension(765, 503), host.currentLogicalSize());

            host.appletResize(1280, 720);
            assertEquals(new Dimension(1280, 720), host.currentLogicalSize());

            URL targetUrl = URI.create("http://127.0.0.1:8000/error_game_crash.ws").toURL();
            applet.getAppletContext().showDocument(targetUrl, "_top");
            assertEquals(List.of("_top:http://127.0.0.1:8000/error_game_crash.ws"), navigated);

            applet.showStatus("Ready");
            assertEquals("Ready", host.lastStatus());
        } finally {
            host.close();
        }
        host.close();
        assertFalse(applet.isActive());
        assertEquals(DesktopAppletHost.LifecycleState.DESTROYED, host.state());
        assertEquals(List.of("init", "start", "stop", "destroy"), calls);
        assertTrue(closed.get());
        assertTrue(events.contains("host.applet.init"));
        assertTrue(events.contains("host.applet.start"));
        assertTrue(events.contains("host.browser.show_document"));
        assertTrue(events.contains("host.applet.destroy"));
    }
}
