package org.open592.runtime.applet;

import java.awt.Image;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.Objects;

/**
 * Host context providing navigation and lifecycle integration for a revision 592 client surface,
 * replacing the removed {@code java.applet.AppletContext} contract.
 */
public interface CompatAppletContext {

    /**
     * Opens an external destination URL in the default host browser window.
     *
     * @param destination target URL to display
     */
    void showDocument(URL destination);

    /**
     * Opens an external destination URL through the configured host browser adapter.
     *
     * @param destination target URL to display
     * @param target logical browser frame target name, or {@code null} for default targeting
     */
    void showDocument(URL destination, String target);

    /**
     * Opens an external destination URI through the configured host browser adapter.
     *
     * @param destination target URI to display
     * @param target logical browser frame target name, or {@code null} for default targeting
     */
    default void showDocument(URI destination, String target) {
        Objects.requireNonNull(destination, "destination");
        try {
            showDocument(destination.toURL(), target);
        } catch (MalformedURLException exception) {
            throw new IllegalArgumentException("Invalid document URI: " + destination, exception);
        }
    }

    /**
     * Displays a transient status message in the host frame if supported.
     *
     * @param status status message text
     */
    default void showStatus(String status) {
    }

    /**
     * Resolves an audio clip resource when supported by the host.
     *
     * @param url audio resource URL
     * @return audio clip handle, or {@code null} when unsupported
     */
    default CompatAudioClip getAudioClip(URL url) {
        return null;
    }

    /**
     * Resolves an image resource when supported by the host.
     *
     * @param url image resource URL
     * @return loaded image, or {@code null} when unsupported
     */
    default Image getImage(URL url) {
        return null;
    }

    /**
     * Finds a hosted compatibility applet by logical name.
     *
     * @param name logical applet identifier
     * @return matching applet, or {@code null} when none is registered under {@code name}
     */
    default CompatApplet getApplet(String name) {
        return null;
    }

    /**
     * Enumerates all compatibility applets registered in this host context.
     *
     * @return enumeration of hosted applets
     */
    default Enumeration<CompatApplet> getApplets() {
        return Collections.emptyEnumeration();
    }

    /**
     * Associates a named stream with this context if supported.
     *
     * @param key stream identifier
     * @param stream stream to associate
     * @throws IOException if storing the stream fails
     */
    default void setStream(String key, InputStream stream) throws IOException {
        throw new UnsupportedOperationException("Applet context streams are not supported.");
    }

    /**
     * Retrieves a previously registered named stream from this context.
     *
     * @param key stream identifier
     * @return registered stream, or {@code null} when absent
     */
    default InputStream getStream(String key) {
        return null;
    }

    /**
     * Iterates over keys of named streams registered in this context.
     *
     * @return iterator over stream keys
     */
    default Iterator<String> getStreamKeys() {
        return Collections.emptyIterator();
    }
}
