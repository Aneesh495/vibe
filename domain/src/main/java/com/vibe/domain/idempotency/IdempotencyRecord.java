package com.vibe.domain.idempotency;

import java.util.Objects;
import java.util.UUID;

/**
 * Cached result of an idempotently executed domain command.
 */
public record IdempotencyRecord(
        IdempotencyKey key,
        long assignedSeq,
        UUID eventId,
        int contentHash,
        byte[] resultPayload,
        long timestamp,
        String semanticFingerprint
) {

    // Historical snapshots and callers may lack the semantic fingerprint.
    public IdempotencyRecord(IdempotencyKey key, long assignedSeq, UUID eventId, int contentHash,
            byte[] resultPayload, long timestamp) {
        this(key, assignedSeq, eventId, contentHash, resultPayload, timestamp, null);
    }

    public IdempotencyRecord {
        Objects.requireNonNull(key, "key must not be null");
        resultPayload = resultPayload != null ? resultPayload : new byte[0];
    }
}
