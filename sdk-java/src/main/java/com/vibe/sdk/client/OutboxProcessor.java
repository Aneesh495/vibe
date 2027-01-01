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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Single ordered delivery owner for every locally accepted message. */
public final class OutboxProcessor implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(OutboxProcessor.class);
    private final VibeClient client;
    private final ExecutorService drainExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "vibe-outbox-drainer");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final AtomicReference<VibeClient.DeliveryEpoch> requested = new AtomicReference<>();
    // An unresolved head blocks this exact authenticated transport epoch.
    // A fresh authentication has a different generation even on token resume.
    private final AtomicReference<VibeClient.DeliveryEpoch> blocked = new AtomicReference<>();
    private final ConcurrentHashMap<String, Ticket> receipts = new ConcurrentHashMap<>();
    private final Runnable beforeRelease;

    record Ticket(String clientMessageId, UUID messageId, VibeClient.DeliveryEpoch epoch,
                  CompletableFuture<CommandResultPayload> result, AtomicInteger phase) {
        // WAITING=0, transport owner CLAIMED=1, receipt decided=2.
        // A connection change between persistence and wake publication must
        // never replace an already claimed transport result with a local ACK.
        boolean claim() { return phase.compareAndSet(0,1); }
        boolean decideLocal() { return phase.compareAndSet(0,2); }
        boolean decideOutcome() { return phase.getAndSet(2)!=2; }
        CommandResultPayload localReceipt() {
            return CommandResultPayload.success(0L,0L,messageId.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    public OutboxProcessor(VibeClient client) {
        this(client, () -> {});
    }

    OutboxProcessor(VibeClient client, Runnable beforeRelease) {
        this.client = client;
        this.beforeRelease = beforeRelease;
    }

    Ticket prepare(VibeClient.LocalSession expected, String clientMessageId, UUID messageId) {
        synchronized (client) {
            VibeClient.DeliveryEpoch epoch=client.activeDeliveryEpoch();
            if (epoch != null && epoch.session()!=expected) epoch=null;
            Ticket ticket=new Ticket(clientMessageId,messageId,epoch,new CompletableFuture<>(),new AtomicInteger());
            if (epoch!=null) receipts.put(clientMessageId,ticket);
            return ticket;
        }
    }

    void discard(Ticket ticket, Throwable failure) {
        if(ticket.decideOutcome()) {
            receipts.remove(ticket.clientMessageId(),ticket);
            ticket.result().completeExceptionally(failure);
        }
    }

    void accepted(VibeClient.LocalSession owner, Ticket ticket) {
        boolean wake=false;
        synchronized (client) {
            VibeClient.DeliveryEpoch now=client.activeDeliveryEpoch();
            if (now!=null && now.session()==owner && !now.equals(blocked.get())) {
                requested.set(now);
                wake=true;
            }
            if (ticket.epoch()==null || !ticket.epoch().equals(now) || ticket.epoch().equals(blocked.get())) {
                // A worker may already have removed the ticket to publish
                // an authoritative result; do not race it with a local ACK.
                if (ticket.decideLocal()) {
                    receipts.remove(ticket.clientMessageId(),ticket);
                    ticket.result().complete(ticket.localReceipt());
                }
            }
        }
        if (wake) scheduleRequested();
    }

    /** Authentication publishes a new epoch; an old blocked epoch cannot suppress it. */
    public void triggerDrain() {
        synchronized (client) {
            VibeClient.DeliveryEpoch expected=client.activeDeliveryEpoch();
            if (expected==null || expected.equals(blocked.get())) return;
            requested.set(expected);
        }
        scheduleRequested();
    }

    private void scheduleRequested() {
        if (!draining.compareAndSet(false,true)) return;
        try {
            drainExecutor.submit(this::runRequested);
        } catch (RejectedExecutionException closed) {
            requested.set(null);
            draining.set(false);
            failAll(closed);
        }
    }

    private void runRequested() {
        VibeClient.DeliveryEpoch expected=requested.getAndSet(null);
        try {
            if (expected!=null && !expected.equals(blocked.get())) drainLoop(expected);
        } finally {
            try {
                beforeRelease.run();
            } finally {
                draining.set(false);
                if (requested.get()!=null) scheduleRequested();
            }
        }
    }

    private boolean current(VibeClient.DeliveryEpoch expected) {
        return expected.equals(client.activeDeliveryEpoch()) && !expected.equals(blocked.get());
    }

    private void finish(OutboxItem item, CommandResultPayload result) {
        Ticket ticket=receipts.get(item.clientMessageId());
        if(ticket!=null && ticket.decideOutcome()) {
            receipts.remove(item.clientMessageId(),ticket);
            ticket.result().completeAsync(() -> result);
        }
    }

    private void fail(OutboxItem item, Throwable failure) {
        Ticket ticket=receipts.get(item.clientMessageId());
        if(ticket!=null && ticket.decideOutcome()) {
            receipts.remove(item.clientMessageId(),ticket);
            CompletableFuture.runAsync(() -> ticket.result().completeExceptionally(failure));
        }
    }

    // Completing application futures can run arbitrary user continuations.
    // Dispatch those away from the delivery owner so a callback issuing the
    // next message cannot prevent the worker from processing it.
    private void deferEpoch(VibeClient.DeliveryEpoch epoch) {
        receipts.forEach((id,ticket) -> {
            if(epoch.equals(ticket.epoch()) && ticket.decideLocal()) {
                receipts.remove(id,ticket);
                ticket.result().completeAsync(ticket::localReceipt);
            }
        });
    }

    private void failAll(Throwable failure) {
        receipts.forEach((id,ticket) -> {
            if(ticket.decideOutcome()) {
                receipts.remove(id,ticket);
                CompletableFuture.runAsync(() -> ticket.result().completeExceptionally(failure));
            }
        });
    }

    private void pause(VibeClient.DeliveryEpoch expected) {
        blocked.set(expected);
        deferEpoch(expected);
    }

    private void retryCount(SqliteClientStorage storage, OutboxItem item) {
        try { storage.incrementOutboxRetry(item.clientMessageId()); }
        catch(Exception error) { log.warn("Failed to update retry count: {}",error.getMessage()); }
    }

    private void drainLoop(VibeClient.DeliveryEpoch expected) {
        var session=expected.session();
        SqliteClientStorage storage=session.storage();
        try {
            while(current(expected)) {
                List<OutboxItem> pending=storage.getPendingOutbox();
                if(pending.isEmpty()) return;
                for(OutboxItem item:pending) {
                    if(!current(expected)) return;
                    try {
                        var command=DomainCommandCodec.decode(ByteBuffer.wrap(item.payload()));
                        if(!session.userId().equals(command.callerUserId()) ||
                                !client.config().deviceId().equals(command.callerDeviceId()) ||
                                !item.clientMessageId().equals(command.clientMessageId()) ||
                                item.commandType()!=command.type()) {
                            fail(item,new IOException("Queued command identity does not match authenticated session"));
                            pause(expected);
                            return;
                        }
                        if(item.commandType()==CommandType.SEND_MESSAGE && !storage.isCurrentQueuedMessage(item)) {
                            Ticket already=receipts.get(item.clientMessageId());
                            if(already!=null && already.decideLocal()) {
                                receipts.remove(item.clientMessageId(),already);
                                already.result().completeAsync(already::localReceipt);
                            }
                            continue;
                        }
                        CommandPayload payload=new CommandPayload(item.commandType(),item.clientMessageId(),
                                item.conversationId(),item.payload());
                        long cid=client.nextCorrelationId();
                        Frame frame=Frame.create(FrameType.COMMAND,cid,payload.encode());
                        Ticket ticket=receipts.get(item.clientMessageId());
                        if(ticket!=null) ticket.claim();
                        Frame response=client.sendForDeliveryEpoch(expected,frame,cid).get(10,TimeUnit.SECONDS);
                        if(response.type()!=FrameType.COMMAND_RESULT)
                            throw new IOException("Unexpected response to queued command: "+response.type());
                        CommandResultPayload result=CommandResultPayload.decode(response.payload().duplicate());
                        if(result.isOutcomeUncertain()) {
                            if(item.commandType()==CommandType.SEND_MESSAGE) {
                                try { client.resolveOutboxResult(session,item,result); }
                                catch(Exception error) {
                                    log.warn("Uncertain receipt validation failed: {}",error.getMessage());
                                }
                            }
                            retryCount(storage,item);
                            blocked.set(expected);
                            finish(item,result);
                            deferEpoch(expected);
                            log.warn("Outbox head {} uncertain; waiting for authentication",item.clientMessageId());
                            return;
                        }
                        try {
                            if(item.commandType()==CommandType.SEND_MESSAGE)
                                client.resolveOutboxResult(session,item,result);
                            else storage.removeOutbox(item.clientMessageId());
                        } catch(Exception settlementFailure) {
                            // Preserve the authoritative response for its online
                            // submitter. The durable head remains unresolved and
                            // later commands must wait for reconciliation.
                            log.warn("Receipt received but local settlement failed: {}",settlementFailure.getMessage());
                            retryCount(storage,item);
                            blocked.set(expected);
                            finish(item,result);
                            deferEpoch(expected);
                            return;
                        }
                        finish(item,result);
                    } catch(Exception failure) {
                        log.warn("Outbox delivery failed for {}: {}",item.clientMessageId(),failure.getMessage());
                        retryCount(storage,item);
                        blocked.set(expected);
                        fail(item,failure);
                        deferEpoch(expected);
                        return;
                    }
                }
            }
        } catch(Exception failure) {
            log.warn("Failed reading ordered outbox: {}",failure.getMessage());
            pause(expected);
        } finally {
            if(!current(expected)) deferEpoch(expected);
        }
    }

    @Override public void close() {
        requested.set(null);
        drainExecutor.shutdownNow();
        failAll(new IOException("Client closed"));
    }
}
