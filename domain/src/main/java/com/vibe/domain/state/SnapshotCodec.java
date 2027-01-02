package com.vibe.domain.state;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.vibe.domain.entity.Conversation;
import com.vibe.domain.entity.Message;
import com.vibe.domain.entity.SocialGraph;
import com.vibe.domain.entity.User;
import com.vibe.domain.idempotency.IdempotencyRecord;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/**
 * Serializes and deserializes deterministic domain snapshots.
 */
public final class SnapshotCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private SnapshotCodec() {
    }

    public record DomainSnapshot(
            long lastAppliedIndex,
            List<User.UserSnapshot> users,
            List<Conversation.ConversationSnapshot> conversations,
            List<Message.MessageSnapshot> messages,
            SocialGraph.SocialGraphSnapshot socialGraph,
            List<IdempotencyRecord> idempotencyRecords
    ) {
    }

    public static void writeSnapshot(DomainStateMachine stateMachine, OutputStream out) throws Exception {
        // Capture one authoritative detached record image, then serialize
        // outside the domain lock. No duplicate history-page implementation.
        MAPPER.writeValue(out, stateMachine.createSnapshot());
    }

    public static byte[] serialize(DomainStateMachine stateMachine) throws Exception {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        writeSnapshot(stateMachine, baos);
        return baos.toByteArray();
    }

    public static DomainSnapshot readSnapshot(InputStream in) throws Exception {
        return MAPPER.readValue(in, DomainSnapshot.class);
    }

    public static DomainSnapshot deserialize(byte[] data) throws Exception {
        return readSnapshot(new java.io.ByteArrayInputStream(data));
    }
}
