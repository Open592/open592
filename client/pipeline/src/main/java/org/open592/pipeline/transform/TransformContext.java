package org.open592.pipeline.transform;

import java.util.Objects;
import org.open592.runtime.logging.Logger;
import org.open592.runtime.platform.ClientLaunchConfig;

/** Shared execution context supplied to every Stage 3 {@link BytecodeTransformer}. */
public final class TransformContext {

    private final Logger logger;
    private final ClientLaunchConfig launchConfig;

    /**
     * Constructs a transform context with an optional structured logger and launch config.
     *
     * @param logger optional structured pipeline logger
     * @param launchConfig client launch configuration governing host/native policies
     */
    public TransformContext(Logger logger, ClientLaunchConfig launchConfig) {
        this.logger = logger;
        this.launchConfig = Objects.requireNonNull(launchConfig, "launchConfig");
    }

    /**
     * Creates a default transform context using local development launch defaults and no logger.
     *
     * @return default transform context
     */
    public static TransformContext defaults() {
        return new TransformContext(null, ClientLaunchConfig.localDefault());
    }

    /**
     * Returns the optional structured logger bound to this context.
     *
     * @return logger, or {@code null}
     */
    public Logger logger() {
        return this.logger;
    }

    /**
     * Returns the active client launch configuration.
     *
     * @return launch configuration
     */
    public ClientLaunchConfig launchConfig() {
        return this.launchConfig;
    }
}
