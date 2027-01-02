package com.vibe.delivery;

import com.vibe.protocol.ErrorCode;
import com.vibe.protocol.Frame;
import com.vibe.protocol.FrameType;
import com.vibe.protocol.payload.ErrorPayload;
import com.vibe.transport.nio.TransportConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Represents an authenticated active user session on a specific device and connection.
 *
 * <p>Enforces bounded queue capacity and backpressure. Coalesces or drops transient signals
 * under load, and terminates slow consumers with a resumable cursor when durable event queues
 * overflow.
 */
public final class UserSession {

    private static final Logger log = LoggerFactory.getLogger(UserSession.class);

    private final String userId;
    private final String deviceId;
    private final TransportConnection connection;
    private final long connectedAt;

    private final Object queueLock = new Object();
    private final AtomicInteger pendingFrames = new AtomicInteger(0);
    private final AtomicLong pendingBytes = new AtomicLong(0L);
    private final AtomicBoolean isTerminated = new AtomicBoolean(false);

    // Tracks last acknowledged delivered sequence per conversation for replay resumption
    private final ConcurrentHashMap<UUID, Long> cursors = new ConcurrentHashMap<>();

    public UserSession(String userId, String deviceId, TransportConnection connection) {
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.deviceId = Objects.requireNonNull(deviceId, "deviceId must not be null");
        this.connection = Objects.requireNonNull(connection, "connection must not be null");
        this.connectedAt = System.currentTimeMillis();
    }

    public String userId() {
        return userId;
    }

    public String deviceId() {
        return deviceId;
    }

    public TransportConnection connection() {
        return connection;
    }

    public long connectedAt() {
        return connectedAt;
    }

    public long getCursor(UUID conversationId) {
        return cursors.getOrDefault(conversationId, 0L);
    }

    public void updateCursor(UUID conversationId, long seq) {
        cursors.compute(conversationId, (k, prev) -> prev == null || seq > prev ? seq : prev);
    }

    public int pendingFrames() {
        return pendingFrames.get();
    }

    public long pendingBytes() {
        return pendingBytes.get();
    }

    public boolean isConnected() {
        return connection.isOpen() && !isTerminated.get();
    }

    /**
     * Attempts to enqueue a frame for delivery to this session's connection with strict backpressure.
     *
     * @param frame The protocol frame to transmit
     * @param isDurable True if this is a durable message/mutation event that must not be silently dropped
     * @param metrics Delivery metrics collector
     * @return true if successfully admitted to the connection queue; false otherwise
     */
    public boolean tryEnqueue(Frame frame, boolean isDurable, DeliveryMetrics metrics) {
        int frameSize = frame.totalSize();
        boolean overflow = false;
        synchronized (queueLock) {
            if (!isConnected()) {
                return false;
            }
            if (pendingFrames.get() >= DeliveryConstants.MAX_PENDING_DELIVERIES_PER_SESSION
                    || frameSize > DeliveryConstants.MAX_PENDING_BYTES_PER_SESSION - pendingBytes.get()) {
                if (!isDurable) {
                    metrics.incrementDroppedSignals();
                    return false;
                }
                if (!isTerminated.compareAndSet(false, true)) {
                    return false;
                }
                overflow = true;
            } else {
                pendingFrames.incrementAndGet();
                pendingBytes.addAndGet(frameSize);
            }
        }

        if (overflow) {
            metrics.incrementSlowConsumersDisconnected();
            log.warn("Slow consumer detected: user {} device {} exceeded queue capacity", userId, deviceId);
            ErrorPayload errorPayload = ErrorPayload.fromErrorCode(
                    ErrorCode.OVERLOAD_SLOW_CONSUMER,
                    "Client delivery queue overflow; reconnect and resume from cursor");
            connection.send(Frame.create(FrameType.ERROR, frame.header().flags(), 0L, errorPayload.encode()));
            connection.close();
            return false;
        }

        // Reservation and release are independent of transport callbacks. In
        // particular, WebSocket completion may run inline with sendTracked.
        AtomicBoolean released = new AtomicBoolean(false);
        Runnable release = () -> {
            if (released.compareAndSet(false, true)) {
                onFrameDrained(frameSize);
            }
        };
        boolean enqueued = false;
        try {
            enqueued = connection.sendTracked(frame, release);
            if (enqueued) {
                metrics.incrementDelivered();
            }
            return enqueued;
        } finally {
            if (!enqueued) {
                release.run();
            }
        }
    }

    private void onFrameDrained(int frameSize) {
        synchronized (queueLock) {
            pendingFrames.decrementAndGet();
            pendingBytes.addAndGet(-frameSize);
        }
    }

    public void close() {
        if (isTerminated.compareAndSet(false, true)) {
            connection.close();
        }
    }
}
