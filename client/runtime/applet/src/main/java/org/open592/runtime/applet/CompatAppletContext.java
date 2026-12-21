package org.open592.runtime.applet;

import java.net.URI;

/**
 * Host context providing navigation and lifecycle integration for a revision 592 client surface.
 */
public interface CompatAppletContext {

    /**
     * Opens an external destination URI through the configured host browser adapter.
     *
     * @param destination target URI to display
     * @param target logical browser frame target name
     */
    void showDocument(URI destination, String target);
}
