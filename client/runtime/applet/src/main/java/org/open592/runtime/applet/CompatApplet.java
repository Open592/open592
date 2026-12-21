package org.open592.runtime.applet;

import java.awt.Panel;
import java.net.URI;

/** Clean-room AWT host surface replacing the removed {@code java.applet.Applet} base class. */
public abstract class CompatApplet extends Panel {

    private static final long serialVersionUID = 1L;

    private CompatAppletStub stub;

    /** Creates an unattached compatibility applet panel. */
    protected CompatApplet() {
        super();
    }

    /**
     * Attaches the host stub used to supply parameters, base URIs, and resize callbacks.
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
        return this.stub != null && this.stub.isActive();
    }

    /**
     * Supplies the configured document base URI.
     *
     * @return document base URI, or {@code null} if unattached
     */
    public URI getDocumentBase() {
        return this.stub != null ? this.stub.getDocumentBase() : null;
    }

    /**
     * Supplies the configured code base URI.
     *
     * @return code base URI, or {@code null} if unattached
     */
    public URI getCodeBase() {
        return this.stub != null ? this.stub.getCodeBase() : null;
    }

    /**
     * Looks up a launch parameter by key.
     *
     * @param name parameter key
     * @return parameter value, or {@code null} when absent or unattached
     */
    public String getParameter(String name) {
        return this.stub != null ? this.stub.getParameter(name) : null;
    }

    /**
     * Supplies the host context from the attached stub.
     *
     * @return host applet context, or {@code null} if unattached
     */
    public CompatAppletContext getAppletContext() {
        return this.stub != null ? this.stub.getAppletContext() : null;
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
