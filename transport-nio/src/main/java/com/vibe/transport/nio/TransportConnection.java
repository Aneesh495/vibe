package com.vibe.transport.nio;

import com.vibe.protocol.Frame;

/**
 * Unified connection contract representing an active client transport session.
 *
 * <p>Implemented by both raw TCP {@link NioConnection} and WebSocket bridge adapters.
 */
public interface TransportConnection {

    long connectionId();

    boolean send(Frame frame);

    /**
     * Admits a frame and invokes drained exactly once on successful local
     * transport completion. Rejected or abandoned frames never report a
     * successful drain. A legacy adapter without a completion signal may
     * conservatively retain its reservation until the session closes.
     * This is not a remote application acknowledgment.
     */
    default boolean sendTracked(Frame frame, Runnable drained) {
        return send(frame);
    }

    boolean isOpen();

    boolean isClosed();

    void close();

    String userId();

    void setUserId(String userId);

    String deviceId();

    void setDeviceId(String deviceId);

    default int negotiatedCapabilities() { return 0; }

    default void setNegotiatedCapabilities(int capabilities) { }

    String username();

    void setUsername(String username);
}
