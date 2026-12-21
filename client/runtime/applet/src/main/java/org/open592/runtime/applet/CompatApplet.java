package org.open592.runtime.applet;

import java.awt.Image;
import java.awt.Panel;
import java.net.MalformedURLException;
import java.net.URISyntaxException;
import java.net.URL;

/** Clean-room AWT host surface replacing the removed {@code java.applet.Applet} base class. */
public class CompatApplet extends Panel {

    private static final long serialVersionUID = 1L;

    private volatile CompatAppletStub stub;

    /** Creates an unattached compatibility applet panel. */
    public CompatApplet() {
        super();
    }

    /**
     * Attaches the host stub used to supply parameters, base URLs, and resize callbacks.
     *
     * @param hostStub host stub implementation
     */
    public final void setStub(CompatAppletStub hostStub) {
        this.stub = hostStub;
    }

    /**
     * Reports whether the attached host stub indicates an active session.
     *
     * @return {@code true} if a stub is attached and active
     */
    public boolean isActive() {
        CompatAppletStub current = this.stub;
        return current != null && current.isActive();
    }

    /**
     * Supplies the configured document base URL.
     *
     * @return document base URL, or {@code null} if unattached
     */
    public URL getDocumentBase() {
        CompatAppletStub current = this.stub;
        return current != null ? current.getDocumentBase() : null;
    }

    /**
     * Supplies the configured code base URL.
     *
     * @return code base URL, or {@code null} if unattached
     */
    public URL getCodeBase() {
        CompatAppletStub current = this.stub;
        return current != null ? current.getCodeBase() : null;
    }

    /**
     * Looks up a launch parameter by key.
     *
     * @param name parameter key
     * @return parameter value, or {@code null} when absent or unattached
     */
    public String getParameter(String name) {
        CompatAppletStub current = this.stub;
        return current != null ? current.getParameter(name) : null;
    }

    /**
     * Supplies the host context from the attached stub.
     *
     * @return host applet context, or {@code null} if unattached
     */
    public CompatAppletContext getAppletContext() {
        CompatAppletStub current = this.stub;
        return current != null ? current.getAppletContext() : null;
    }

    /**
     * Requests a status message update through the attached host context.
     *
     * @param message status message text
     */
    public void showStatus(String message) {
        CompatAppletContext context = getAppletContext();
        if (context != null) {
            context.showStatus(message);
        }
    }

    /**
     * Resolves an image resource from the attached host context.
     *
     * @param url absolute image URL
     * @return image handle, or {@code null} when unavailable
     */
    public Image getImage(URL url) {
        CompatAppletContext context = getAppletContext();
        return context != null ? context.getImage(url) : null;
    }

    /**
     * Resolves a relative image resource against {@code baseUrl} through the attached host context.
     *
     * @param baseUrl base URL for resolution
     * @param name relative image resource path
     * @return image handle, or {@code null} when resolution fails or context is unattached
     */
    public Image getImage(URL baseUrl, String name) {
        if (baseUrl == null || name == null) {
            return null;
        }
        try {
            URL resolved = baseUrl.toURI().resolve(name).toURL();
            return getImage(resolved);
        } catch (URISyntaxException | MalformedURLException | IllegalArgumentException ignored) {
            return null;
        }
    }

    /**
     * Resolves an audio clip resource from the attached host context.
     *
     * @param url absolute audio URL
     * @return audio clip handle, or {@code null} when unavailable
     */
    public CompatAudioClip getAudioClip(URL url) {
        CompatAppletContext context = getAppletContext();
        return context != null ? context.getAudioClip(url) : null;
    }

    /**
     * Returns descriptive information about this compatibility applet.
     *
     * @return applet description string
     */
    public String getAppletInfo() {
        return "";
    }

    /**
     * Returns metadata describing supported launch parameters.
     *
     * @return parameter descriptor matrix
     */
    public String[][] getParameterInfo() {
        return new String[0][0];
    }

    /** Initializes component state before the client loop starts. */
    public void init() {
    }

    /** Starts or resumes client execution. */
    public void start() {
    }

    /** Pauses client execution when the host window becomes inactive or closes. */
    public void stop() {
    }

    /** Releases resources owned by the hosted client surface. */
    public void destroy() {
    }
}
