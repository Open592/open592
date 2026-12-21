package org.open592.runtime.applet;

import java.net.URL;

/** Handler invoked when a hosted {@link CompatApplet} requests external document navigation. */
@FunctionalInterface
public interface DocumentNavigationHandler {

    /**
     * Opens or handles a requested document URL.
     *
     * @param destination target URL
     * @param target logical browser frame target, or {@code null}
     */
    void openDocument(URL destination, String target);
}
