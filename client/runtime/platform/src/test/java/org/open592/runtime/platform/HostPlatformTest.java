package org.open592.runtime.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link HostPlatform}. */
public final class HostPlatformTest {

    /** Verifies Windows, Linux, and macOS normalization across x86_64 and aarch64. */
    @Test
    public void parsesSupported64BitTargetsAndLibraryFilenames() {
        HostPlatform win = HostPlatform.parse("Windows 11", "amd64", "10.0", 27);
        assertEquals(HostPlatform.OperatingSystem.WINDOWS, win.os());
        assertEquals(HostPlatform.Architecture.X86_64, win.architecture());
        assertEquals("windows-x86_64", win.targetKey());
        assertEquals("", win.sharedLibraryPrefix());
        assertEquals(".dll", win.sharedLibraryExtension());
        assertEquals("jaggl.dll", win.mapLibraryFilename("jaggl"));
        assertTrue(win.isModernJava());

        HostPlatform linux = HostPlatform.parse("Linux", "x86_64", "6.8", 27);
        assertEquals("linux-x86_64", linux.targetKey());
        assertEquals("libjaggl.so", linux.mapLibraryFilename("jaggl"));

        HostPlatform mac = HostPlatform.parse("Mac OS X", "aarch64", "15.2", 27);
        assertEquals("macos-aarch64", mac.targetKey());
        assertEquals("libjagmisc.dylib", mac.mapLibraryFilename("jagmisc"));
    }

    /** Ensures unsupported 32-bit architectures fail loudly instead of falling back. */
    @Test
    public void rejectsUnsupportedArchitecturesAndOperatingSystems() {
        assertThrows(UnsupportedOperationException.class,
                () -> HostPlatform.parse("Windows 11", "x86", "10.0", 27));
        assertThrows(UnsupportedOperationException.class,
                () -> HostPlatform.parse("SunOS", "amd64", "5.11", 27));
    }

    /** Verifies modern Java version detection across legacy 1.x and JDK 27 strings. */
    @Test
    public void recognizesModernJavaVersionsCorrectly() {
        assertTrue(HostPlatform.isModernJavaVersion("27.0.1.1"));
        assertTrue(HostPlatform.isModernJavaVersion("21"));
        assertTrue(HostPlatform.isModernJavaVersion("17.0.12"));
        assertTrue(HostPlatform.isModernJavaVersion("1.5.0_22"));
        assertTrue(HostPlatform.isModernJavaVersion("1.8.0_402"));
        assertFalse(HostPlatform.isModernJavaVersion("1.4.2"));
        assertFalse(HostPlatform.isModernJavaVersion("1.1"));
        assertFalse(HostPlatform.isModernJavaVersion(""));
        assertFalse(HostPlatform.isModernJavaVersion(null));
    }
}
