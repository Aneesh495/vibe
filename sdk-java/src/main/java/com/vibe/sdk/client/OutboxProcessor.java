package com.vibe.sdk.client;

import com.vibe.domain.command.DomainCommandCodec;
import com.vibe.protocol.Frame;
import com.vibe.protocol.FrameType;
import com.vibe.protocol.payload.CommandPayload;
import com.vibe.protocol.payload.CommandResultPayload;
import com.vibe.protocol.payload.CommandType;
import com.vibe.sdk.storage.OutboxItem;
import com.vibe.sdk.storage.SqliteClientStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Background worker responsible for draining offline outbox items when connectivity is restored.
 */
public final class OutboxProcessor implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(OutboxProcessor.class);

    private final VibeClient client;
    private final ExecutorService drainExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "vibe-outbox-drainer");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean draining = new AtomicBoolean(false);
    // Level-triggered wake: a resume that races with an active worker must
    // still be observed when that worker releases its ownership.
    private final AtomicReference<VibeClient.LocalSession> requested = new AtomicReference<>();
    private final Runnable beforeRelease;

    public OutboxProcessor(VibeClient client) {
        this(client, () -> {});
    }

    OutboxProcessor(VibeClient client, Runnable beforeRelease) {
        this.client = client;
        this.beforeRelease = beforeRelease;
    }

    /**
     * Triggers asynchronous draining of any pending items in the offline outbox.
     */
    public void triggerDrain() {
        // Capture and publish under the client's session monitor so an old
        // account's delayed request cannot overwrite a newer authenticated wake.
        synchronized (client) {
            VibeClient.LocalSession expected = client.activeSession();
            if (expected == null) return;
            requested.set(expected);
        }
        scheduleRequested();
    }

    private void scheduleRequested() {
        if (!draining.compareAndSet(false, true)) return;
        try {
            drainExecutor.submit(this::runRequested);
        } catch (RejectedExecutionException closed) {
            requested.set(null);
            draining.set(false);
        }
    }

    private void runRequested() {
        try {
            VibeClient.LocalSession expected = requested.getAndSet(null);
            if (expected != null) drainLoop(expected);
        } finally {
            try {
                beforeRelease.run();
            } finally {
                // Release ownership before checking the published wake. A
                // concurrent trigger either takes ownership itself or leaves
                // its request for us. The worker never self-retries a failed
                // command without another externally published wake.
                draining.set(false);
                if (requested.get() != null) scheduleRequested();
            }
        }
    }

    private void drainLoop(VibeClient.LocalSession expected) {
        SqliteClientStorage storage = expected.storage();
        try {
            while (client.activeSession() == expected) {
                List<OutboxItem> pending = storage.getPendingOutbox();
                if (pending.isEmpty()) {
                    break;
                }

                for (OutboxItem item : pending) {
                    if (client.activeSession() != expected) break;

                    try {
                        var command = DomainCommandCodec.decode(ByteBuffer.wrap(item.payload()));
                        if (!expected.userId().equals(command.callerUserId()) ||
                                !client.config().deviceId().equals(command.callerDeviceId()) ||
                                !item.clientMessageId().equals(command.clientMessageId()) ||
                                item.commandType() != command.type()) {
                            log.warn("Retaining outbox command with mismatched authenticated identity");
                            return;
                        }
                        if (item.commandType() == CommandType.SEND_MESSAGE
                                && !storage.isCurrentQueuedMessage(item)) {
                            continue;
                        }
                        CommandPayload cmdPayload = new CommandPayload(
                                item.commandType(),
                                item.clientMessageId(),
                                item.conversationId(),
                                item.payload()
                        );

                        long correlationId = client.nextCorrelationId();
                        Frame frame = Frame.create(FrameType.COMMAND, correlationId, cmdPayload.encode());

                        CompletableFuture<Frame> responseFuture = client.sendForSession(expected, frame, correlationId);
                        Frame resp = responseFuture.get(10, TimeUnit.SECONDS);

                        if (resp.type() == FrameType.COMMAND_RESULT) {
                            CommandResultPayload resPayload = CommandResultPayload.decode(resp.payload().duplicate());
                            if (resPayload.isOutcomeUncertain()) {
                                if (item.commandType() == CommandType.SEND_MESSAGE) {
                                    client.resolveOutboxResult(expected, item, resPayload);
                                }
                                storage.incrementOutboxRetry(item.clientMessageId());
                                log.warn("Outbox item {} has an uncertain durability result; retry on reconnection",
                                        item.clientMessageId());
                                return; // Never spin on an unresolved command in this drain.
                            }
                            if (item.commandType() == CommandType.SEND_MESSAGE) {
                                client.resolveOutboxResult(expected, item, resPayload);
                            } else {
                                storage.removeOutbox(item.clientMessageId());
                            }
                            if (resPayload.isSuccess()) {
                                log.debug("Successfully drained outbox item {}", item.clientMessageId());
                            } else {
                                String errorMsg = new String(resPayload.payload(), StandardCharsets.UTF_8);
                                log.warn("Outbox item {} rejected by server: {}", item.clientMessageId(), errorMsg);
                            }
                        } else {
                            log.warn("Unexpected response to outbox item {}: {}", item.clientMessageId(), resp.type());
                            storage.incrementOutboxRetry(item.clientMessageId());
                            return;
                        }
                    } catch (Exception e) {
                        log.warn("Failed to drain outbox item {}: {}", item.clientMessageId(), e.getMessage());
                        try {
                            storage.incrementOutboxRetry(item.clientMessageId());
                        } catch (Exception se) {
                            log.error("Failed to update retry count: {}", se.getMessage());
                        }
                        // Pause before next attempt if network threw
                        return;
                    }
                }
            }
        } catch (Exception e) {
            log.error("Error in outbox drain loop: {}", e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        requested.set(null);
        drainExecutor.shutdownNow();
    }
}
