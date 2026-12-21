package org.open592.runtime.applet;

import java.net.URL;

/**
 * Host stub supplying base URLs, launch parameters, and resize callbacks to {@link CompatApplet},
 * replacing the removed {@code java.applet.AppletStub} contract.
 */
public interface CompatAppletStub {

    /**
     * Reports whether the hosted client surface is currently active.
     *
     * @return {@code true} when active
     */
    boolean isActive();

    /**
     * Supplies the document base URL configured for the client session.
     *
     * @return configured document base URL
     */
    URL getDocumentBase();

    /**
     * Supplies the code base URL configured for asset resolution.
     *
     * @return configured code base URL
     */
    URL getCodeBase();

    /**
     * Looks up a launch parameter by key.
     *
     * @param name parameter key
     * @return parameter value, or {@code null} when absent
     */
    String getParameter(String name);

    /**
     * Supplies the host context associated with this stub.
     *
     * @return host applet context
     */
    CompatAppletContext getAppletContext();

    /**
     * Requests that the host container resize the client surface.
     *
     * @param width target logical width in pixels
     * @param height target logical height in pixels
     */
    void appletResize(int width, int height);
}
