package org.open592.runtime.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link ClientLaunchConfig}. */
public final class ClientLaunchConfigTest {

    /** Verifies applet parameter generation and scoped host allowlist policy. */
    @Test
    public void builds592ParametersAndEnforcesHostPolicy() {
        ClientLaunchConfig config = ClientLaunchConfig.builder().gameHost("127.0.0.1")
                .gamePort(43594).js5Port(43594).codebase(URI.create("http://localhost:8000/"))
                .worldId(14).language(0).renderer(ClientLaunchConfig.GraphicsRenderer.SAFE_MODE)
                .allowHost("dev.open592.local").build();

        Map<String, String> params = config.toAppletParameters();
        assertEquals("14", params.get("worldid"));
        assertEquals("0", params.get("lang"));
        assertEquals("1", params.get("sitesettings_member"));
        assertEquals("safe", params.get("open592_renderer"));

        assertTrue(config.allowsHost("127.0.0.1"));
        assertTrue(config.allowsHost("localhost"));
        assertTrue(config.allowsHost("::1"));
        assertTrue(config.allowsHost("192.168.1.42"));
        assertTrue(config.allowsHost("world1.runescape.com"));
        assertTrue(config.allowsHost("dev.open592.local"));
        assertFalse(config.allowsHost("evil.example.org"));
        assertFalse(config.allowsHost(null));

        ClientLaunchConfig.registerAllowedHosts(List.of("custom.local"));
        try {
            assertTrue(ClientLaunchConfig.isAllowedHost("custom.local"));
            assertTrue(ClientLaunchConfig.isAllowedHost("localhost"));
            assertFalse(ClientLaunchConfig.isAllowedHost("untrusted.invalid"));
        } finally {
            ClientLaunchConfig.resetAllowedHosts();
        }
    }
}
