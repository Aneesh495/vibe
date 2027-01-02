package com.vibe.transport.nio;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * Non-blocking TLS 1.3 / 1.2 handler wrapping a JSSE SSLEngine for Java NIO.
 *
 * <p>Manages handshake progression, wrap/unwrap state machines, delegated tasks,
 * buffer resizing under bounds, and close_notify sequences.
 */
public final class SslEngineHandler {

    private static final Logger log = LoggerFactory.getLogger(SslEngineHandler.class);
    private static final int MAX_BUFFER_SIZE = 2 * 1024 * 1024; // 2 MiB bound

    private final SSLEngine sslEngine;
    private final Executor taskExecutor;

    private ByteBuffer netIn;
    private ByteBuffer appIn;
    private ByteBuffer netOut;

    private boolean handshakeFinished = false;
    private boolean isClosed = false;

    public SslEngineHandler(SSLEngine sslEngine, Executor taskExecutor) {
        this.sslEngine = Objects.requireNonNull(sslEngine, "SSLEngine must not be null");
        this.taskExecutor = taskExecutor != null ? taskExecutor : Runnable::run;

        SSLSession session = sslEngine.getSession();
        int appBufferSize = Math.max(session.getApplicationBufferSize(), 32 * 1024);
        int netBufferSize = Math.max(session.getPacketBufferSize(), 32 * 1024);

        this.appIn = ByteBuffer.allocate(appBufferSize);
        this.netIn = ByteBuffer.allocate(netBufferSize);
        this.netOut = ByteBuffer.allocate(netBufferSize);
        this.netOut.limit(0); // empty buffer in read mode between wraps
    }

    public SSLEngine sslEngine() {
        return sslEngine;
    }

    public boolean isHandshakeFinished() {
        return handshakeFinished;
    }

    public void beginHandshake() throws SSLException {
        sslEngine.beginHandshake();
    }

    /**
     * Unwraps incoming network bytes into decrypted application bytes.
     *
     * @param plainTextConsumer consumer receiving decrypted application bytes ready for decoding
     * @return true if data was processed or handshake progressed
     */
    public synchronized boolean unwrap(WritableByteChannel channel, ByteBuffer externalNetIn, PlainTextConsumer plainTextConsumer)
            throws IOException {
        if (isClosed) {
            return false;
        }

        // Transfer any external network bytes into netIn
        if (externalNetIn != null && externalNetIn.hasRemaining()) {
            netIn = ensureCapacity(netIn, externalNetIn.remaining());
            netIn.put(externalNetIn);
        }

        netIn.flip();
        try {
            while (netIn.hasRemaining()) {
                SSLEngineResult result = sslEngine.unwrap(netIn, appIn);
                SSLEngineResult.Status status = result.getStatus();

                if (status == SSLEngineResult.Status.OK) {
                    processHandshakeStatus(channel, result.getHandshakeStatus());
                } else if (status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                    // netIn is in read mode here. Compact in finally so the next
                    // append can grow the write-mode buffer without losing the suffix.
                    break;
                } else if (status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                    appIn = resizeBuffer(appIn, sslEngine.getSession().getApplicationBufferSize() * 2);
                } else if (status == SSLEngineResult.Status.CLOSED) {
                    isClosed = true;
                    return false;
                }
            }
        } finally {
            netIn.compact();
        }

        // Deliver any decrypted application bytes
        if (appIn.position() > 0) {
            appIn.flip();
            try {
                plainTextConsumer.accept(appIn);
            } finally {
                appIn.compact();
            }
        }

        return true;
    }

    /**
     * Encrypts outgoing cleartext application bytes and writes them to the socket channel.
     *
     * @param appData cleartext application buffer
     * @param channel destination socket channel
     */
    public synchronized boolean hasPendingOutput() {
        return netOut.hasRemaining()
                || sslEngine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP;
    }

    private boolean flushPending(WritableByteChannel channel) throws IOException {
        while (netOut.hasRemaining()) {
            if (channel.write(netOut) == 0) {
                return false;
            }
        }
        return true;
    }

    public synchronized boolean wrap(ByteBuffer appData, WritableByteChannel channel) throws IOException {
        if (isClosed || !flushPending(channel)) {
            return false;
        }
        processHandshakeStatus(channel, sslEngine.getHandshakeStatus());
        if (!flushPending(channel)) {
            return false;
        }
        while (appData.hasRemaining()) {
            if (sslEngine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_UNWRAP) {
                return false;
            }
            netOut.clear();
            SSLEngineResult result = sslEngine.wrap(appData, netOut);
            netOut.flip();
            SSLEngineResult.Status status = result.getStatus();
            if (status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                growOutput();
                continue;
            }
            if (status == SSLEngineResult.Status.CLOSED) {
                isClosed = true;
                flushPending(channel);
                return false;
            }
            if (!flushPending(channel)) {
                // Keep the unread ciphertext in read mode for the next
                // writable notification, even if appData is exhausted.
                return false;
            }
            processHandshakeStatus(channel, result.getHandshakeStatus());
            if (!flushPending(channel)) {
                return false;
            }
            if (result.bytesConsumed() == 0 && result.bytesProduced() == 0
                    && appData.hasRemaining()) {
                return false;
            }
        }
        return !netOut.hasRemaining();
    }

    private void growOutput() {
        int newCapacity = Math.max(netOut.capacity() * 2,
                sslEngine.getSession().getPacketBufferSize());
        if (newCapacity > MAX_BUFFER_SIZE) {
            throw new IllegalStateException("TLS output buffer exceeds bound");
        }
        ByteBuffer expanded = ByteBuffer.allocate(newCapacity);
        expanded.put(netOut);
        expanded.flip();
        netOut = expanded;
    }

    /**
     * Advances handshake state transitions and preserves pending ciphertext
     * across zero-write notifications.
     */
    public synchronized void processHandshakeStatus(WritableByteChannel channel, SSLEngineResult.HandshakeStatus status) throws IOException {
        if (!flushPending(channel)) {
            return;
        }
        while (status != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
                && status != SSLEngineResult.HandshakeStatus.FINISHED) {
            if (status == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                Runnable task;
                // The engine cannot safely resume until its delegated tasks
                // have completed; execute the tasks in this serialized path.
                while ((task = sslEngine.getDelegatedTask()) != null) {
                    task.run();
                }
                status = sslEngine.getHandshakeStatus();
            } else if (status == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                netOut.clear();
                SSLEngineResult res = sslEngine.wrap(ByteBuffer.allocate(0), netOut);
                netOut.flip();
                if (res.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                    growOutput();
                    continue;
                }
                if (!flushPending(channel)) {
                    return;
                }
                status = res.getHandshakeStatus();
                if (res.getStatus() == SSLEngineResult.Status.CLOSED) {
                    isClosed = true;
                    return;
                }
                if (status == SSLEngineResult.HandshakeStatus.NEED_WRAP
                        && res.bytesConsumed() == 0 && res.bytesProduced() == 0) {
                    return;
                }
            } else {
                break;
            }
        }
        if (status == SSLEngineResult.HandshakeStatus.FINISHED
                || status == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
            handshakeFinished = true;
        }
    }

    /** Best-effort nonblocking close; the connection owns socket teardown. */
    public synchronized void close(WritableByteChannel channel) {
        if (isClosed) {
            return;
        }
        isClosed = true;
        try {
            sslEngine.closeOutbound();
            if (!flushPending(channel)) {
                return;
            }
            netOut.clear();
            sslEngine.wrap(ByteBuffer.allocate(0), netOut);
            netOut.flip();
            flushPending(channel);
        } catch (Exception e) {
            log.debug("Error while sending TLS close_notify: {}", e.getMessage());
        }
    }

    // Both growth helpers receive a write-mode buffer. Retain exactly the
    // bytes already written and leave the replacement ready for appending.
    private ByteBuffer resizeBuffer(ByteBuffer old, int requiredCapacity) {
        if (requiredCapacity > MAX_BUFFER_SIZE || old.capacity() >= MAX_BUFFER_SIZE) {
            throw new IllegalStateException("TLS buffer resize exceeds bound " + MAX_BUFFER_SIZE);
        }
        int capacity = Math.min(MAX_BUFFER_SIZE, Math.max(old.capacity() * 2, requiredCapacity));
        ByteBuffer expanded = ByteBuffer.allocate(capacity);
        old.flip();
        expanded.put(old);
        return expanded;
    }

    private ByteBuffer ensureCapacity(ByteBuffer buffer, int additionalBytes) {
        if (additionalBytes > MAX_BUFFER_SIZE - buffer.position()) {
            throw new IllegalStateException("TLS input buffer exceeds bound " + MAX_BUFFER_SIZE);
        }
        if (buffer.remaining() >= additionalBytes) {
            return buffer;
        }
        return resizeBuffer(buffer, buffer.position() + additionalBytes);
    }

    @FunctionalInterface
    public interface PlainTextConsumer {
        void accept(ByteBuffer plainText) throws IOException;
    }
}
