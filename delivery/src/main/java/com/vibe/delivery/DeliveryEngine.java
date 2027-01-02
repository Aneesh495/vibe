package com.vibe.delivery;

import com.vibe.domain.entity.Conversation;
import com.vibe.domain.entity.ConversationMember;
import com.vibe.domain.event.DomainEvent;
import com.vibe.domain.event.MessageSentEvent;
import com.vibe.domain.state.DomainStateMachine;
import com.vibe.protocol.Frame;
import com.vibe.protocol.FrameType;
import com.vibe.protocol.payload.ConversationEventPayload;
import com.vibe.protocol.payload.ContentSnapshotPayload;
import com.vibe.protocol.payload.HandshakeAckPayload;
import com.vibe.protocol.payload.ReplayPageResultPayload;
import com.vibe.protocol.payload.ReplayPageRowPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.LinkedHashSet;
import com.vibe.protocol.payload.PayloadCodecUtil;
import java.util.Objects;
import java.util.UUID;

/**
 * High-throughput fanout and delivery engine.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Serialized ordered fanout per conversation lane</li>
 *   <li>Concurrent execution across independent conversation lanes</li>
 *   <li>Multi-device synchronization for senders and recipients</li>
 *   <li>Strict per-session backpressure and slow-consumer eviction with resumable cursors</li>
 *   <li>Signal coalescing for transient presence/typing updates under pressure</li>
 * </ul>
 */
public final class DeliveryEngine implements Closeable {

    private static final Logger log = LoggerFactory.getLogger(DeliveryEngine.class);

    private final SessionRegistry sessionRegistry;
    private final DeliveryLanePool lanePool;
    private final SignalCoalescer signalCoalescer;
    private final DeliveryMetrics metrics;
    private final DomainStateMachine stateMachine;

    public DeliveryEngine(DomainStateMachine stateMachine, int laneCount) {
        this.stateMachine = Objects.requireNonNull(stateMachine, "stateMachine must not be null");
        this.metrics = new DeliveryMetrics();
        this.sessionRegistry = new SessionRegistry(metrics);
        this.lanePool = new DeliveryLanePool(laneCount > 0 ? laneCount : DeliveryConstants.DEFAULT_LANE_COUNT);
        this.signalCoalescer = new SignalCoalescer(metrics);
        this.metrics.setActiveLanes(lanePool.poolSize());
    }

    public SessionRegistry sessionRegistry() {
        return sessionRegistry;
    }

    public DeliveryMetrics metrics() {
        return metrics;
    }

    public SignalCoalescer signalCoalescer() {
        return signalCoalescer;
    }

    public DeliveryLanePool lanePool() {
        return lanePool;
    }

    /**
     * Dispatches a committed durable domain event into the appropriate serialized conversation lane.
     */
    public void dispatchDomainEvent(DomainEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        metrics.incrementDispatched();

        UUID conversationId = event.conversationId();
        DeliveryLane lane = lanePool.getLane(conversationId);

        lane.execute(() -> {
            try {
                Conversation conversation = stateMachine.getConversation(conversationId);
                if (conversation == null) {
                    log.warn("Cannot fan out event {}: conversation {} not found", event.eventId(), conversationId);
                    return;
                }

                // Convert domain event into wire frame once for all recipients
                Frame wireFrame = toWireFrame(event);

                for (String userId : stateMachine.deliveryRecipients(event)) {
                    List<UserSession> sessions = sessionRegistry.getSessionsForUser(userId);
                    for (UserSession session : sessions) {
                        if (session.tryEnqueue(wireFrame, true, metrics)) {
                            session.updateCursor(conversationId, event.seqNumber());
                        } else {
                            // A rejected durable frame must not be followed by
                            // a higher admitted cursor on this connection.
                            session.close();
                        }
                    }
                }
            } catch (Exception e) {
                log.error("Error during serialized fanout of event {} on conversation {}",
                        event.eventId(), conversationId, e);
            }
        });
    }

    /**
     * Dispatches a transient (non-durable) conversation signal (e.g. typing or presence).
     */
    public void dispatchTransientSignal(UUID conversationId, String senderUserId, short signalType, byte[] payload) {
        metrics.incrementDispatched();
        signalCoalescer.putSignal(conversationId, senderUserId, signalType, null);

        DeliveryLane lane = lanePool.getLane(conversationId);
        lane.execute(() -> {
            try {
                Conversation conversation = stateMachine.getConversation(conversationId);
                if (conversation == null) {
                    return;
                }

                ConversationEventPayload eventPayload = new ConversationEventPayload(
                        conversationId,
                        -1L, // Non-durable signals carry sequence -1
                        UUID.randomUUID(),
                        signalType,
                        senderUserId,
                        System.currentTimeMillis(),
                        payload
                );

                Frame frame = Frame.create(FrameType.CONVERSATION_EVENT, 0L, eventPayload.encode());

                for (ConversationMember member : conversation.members().values()) {
                    // Do not echo typing to the sender's own device
                    if (member.userId().equals(senderUserId)) {
                        continue;
                    }
                    List<UserSession> sessions = sessionRegistry.getSessionsForUser(member.userId());
                    for (UserSession session : sessions) {
                        session.tryEnqueue(frame, false, metrics);
                    }
                }
            } catch (Exception e) {
                log.warn("Error fanning out transient signal for conv {}", conversationId, e);
            }
        });
    }

    /**
     * Replays committed messages for a reconnecting client resuming from a cursor.
     */
    public void replayConversation(UUID conversationId, long fromSeq, int limit, UserSession session) {
        replayConversation(conversationId, fromSeq, limit, session, null);
    }

    public void replayConversation(UUID conversationId, long fromSeq, int limit, UserSession session,
                                   List<UUID> knownReactionParents) {
        Objects.requireNonNull(conversationId, "conversationId must not be null");
        Objects.requireNonNull(session, "session must not be null");
        if (knownReactionParents != null && knownReactionParents.size() > 100)
            throw new IllegalArgumentException("Too many reaction parents");
        boolean includeMutation = (session.connection().negotiatedCapabilities() &
                HandshakeAckPayload.CAP_REPLAY_CONTENT) != 0;
        var messages = stateMachine.visibleReplayMessages(conversationId, session.userId(), fromSeq,
                knownReactionParents == null ? limit : Math.min(limit, 100), includeMutation);
        log.info("Replaying {} committed messages for conversation {} from seq {} to user {}",
                messages.size(), conversationId, fromSeq, session.userId());

        for (var projection : messages) {
            var event = projection.send();
            Frame frame = toReplayFrame(projection);
            if (!session.tryEnqueue(frame, true, metrics)) {
                session.close();
                return;
            }
            session.updateCursor(conversationId, event.seqNumber());
        }
        if (knownReactionParents != null) {
            var parents = new LinkedHashSet<>(knownReactionParents);
            messages.forEach(m -> parents.add(m.send().messageId()));
            replayReactionSnapshots(conversationId, session, parents);
        }
    }

    /**
     * Send a finite captured page with one correlated terminal receipt.
     * Page admission does not move cumulative delivery/ACK state.
     */
    public void enqueueReplayPage(DomainStateMachine.ReplayPage page, UserSession session, long correlationId) {
        boolean identityRows = HandshakeAckPayload.hasReplayPageIdentity(session.connection().negotiatedCapabilities());
        for (var projection : page.messages()) {
            Frame correlated;
            if (identityRows) {
                var event = projection.send();
                var send = ConversationEventPayload.decode(toWireFrame(event).payload().duplicate());
                var row = projection.mutation();
                ContentSnapshotPayload mutation = row == null ? null : new ContentSnapshotPayload(
                        row.conversationId(), row.messageId(), row.sendSeq(), row.mutationSeq(), row.watermark(),
                        row.senderUserId(), row.mutationActorUserId(), row.replyToMessageId(),
                        row.editedAt(), row.deleted(), row.content());
                // A digest of a deleted or edited original body is sensitive.
                // Only its authenticated sender can use it to reconcile their outbox.
                String digest = session.userId().equals(event.senderUserId()) ? projection.originalSendDigest() : null;
                var payload = new ReplayPageRowPayload(send, mutation, digest);
                correlated = Frame.create(FrameType.REPLAY_PAGE_ROW, correlationId, payload.encode());
            } else {
                Frame event = toReplayFrame(projection);
                correlated = Frame.create(FrameType.CONVERSATION_EVENT, correlationId, event.payload().duplicate());
            }
            if (!session.tryEnqueue(correlated, true, metrics)) {
                session.close();
                return;
            }
        }
        var receipt = new ReplayPageResultPayload(page.conversationId(), page.afterSeq(),
                page.watermark(), page.nextAfterSeq(), page.messages().size(), page.hasMore());
        if (!session.tryEnqueue(Frame.create(FrameType.REPLAY_PAGE_RESULT, correlationId, receipt.encode()),
                true, metrics)) session.close();
    }

    // A negotiated replay extension is part of the same frame as the send.
    // It is never an independent delivery cursor or a second queued frame.
    private static Frame toReplayFrame(DomainStateMachine.ReplayProjection projection) {
        var event = projection.send();
        var row = projection.mutation();
        if (row == null) return toWireFrame(event);
        var snapshot = new ContentSnapshotPayload(row.conversationId(), row.messageId(), row.sendSeq(),
                row.mutationSeq(), row.watermark(), row.senderUserId(), row.mutationActorUserId(),
                row.replyToMessageId(), row.editedAt(), row.deleted(), row.content()).encode();
        var send = event.encodePayload();
        ByteBuffer combined = ByteBuffer.allocate(send.remaining() + snapshot.remaining());
        combined.put(send).put(snapshot);
        var payload = new ConversationEventPayload(event.conversationId(), event.seqNumber(),
                event.eventId(), event.eventType(), event.senderUserId(), event.timestamp(), combined.array());
        return Frame.create(FrameType.CONVERSATION_EVENT, 0L, payload.encode());
    }

    public void replayReactionSnapshots(UUID conversationId, UserSession session,
                                        java.util.Collection<UUID> parents) {
        replayReactionSnapshots(conversationId, session, parents, 0L);
    }

    public int replayReactionSnapshots(UUID conversationId, UserSession session,
                                       java.util.Collection<UUID> parents, long correlationId) {
        Objects.requireNonNull(conversationId);
        Objects.requireNonNull(session);
        Objects.requireNonNull(parents);
        // Reconnect may add 100 replayed parents to the 100 supplied;
        // selected requests are independently limited to 100 by the codec.
        if (parents.size() > 200) throw new IllegalArgumentException("Too many reaction parents");
        var snapshots = stateMachine.reactionSnapshots(conversationId, session.userId(), parents);
        for (var snapshot : snapshots) {
            int size = 19;
            for (var actor : snapshot.actors()) {
                size += PayloadCodecUtil.stringByteLength(actor.emoji());
                size += PayloadCodecUtil.stringByteLength(actor.userId());
            }
            ByteBuffer body = ByteBuffer.allocate(size);
            PayloadCodecUtil.writeUUID(body, snapshot.messageId());
            body.put((byte) (snapshot.complete() ? 0 : 1));
            body.putShort((short) snapshot.actors().size());
            for (var actor : snapshot.actors()) {
                PayloadCodecUtil.writeString(body, actor.emoji());
                PayloadCodecUtil.writeString(body, actor.userId());
            }
            var payload = new ConversationEventPayload(conversationId, snapshot.watermark(),
                    UUID.randomUUID(), ConversationEventPayload.EVENT_REACTION_SNAPSHOT,
                    "", System.currentTimeMillis(), body.array());
            // Snapshot watermark is not a message/event delivery cursor.
            session.tryEnqueue(Frame.create(FrameType.CONVERSATION_EVENT, correlationId, payload.encode()), true, metrics);
        }
        return snapshots.size();
    }

    private static Frame toWireFrame(DomainEvent event) {
        ByteBuffer payloadBuf = event.encodePayload();
        byte[] payloadBytes = new byte[payloadBuf.remaining()];
        payloadBuf.get(payloadBytes);

        ConversationEventPayload convPayload = new ConversationEventPayload(
                event.conversationId(),
                event.seqNumber(),
                event.eventId(),
                event.eventType(),
                event.senderUserId(),
                event.timestamp(),
                payloadBytes
        );

        return Frame.create(FrameType.CONVERSATION_EVENT, 0L, convPayload.encode());
    }

    @Override
    public void close() {
        log.info("Closing DeliveryEngine...");
        lanePool.close();
    }
}
