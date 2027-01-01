package com.vibe.sdk.client;

import com.vibe.sdk.config.VibeClientConfig;
import java.io.IOException;
import java.sql.SQLException;

/** Test construction bridge for the package-local drain lifecycle seam. */
public final class ControlledOutboxClient {
    private ControlledOutboxClient() {}

    public static VibeClient create(VibeClientConfig config, Runnable beforeDrainRelease)
            throws SQLException, IOException {
        return new VibeClient(config, beforeDrainRelease);
    }
}
