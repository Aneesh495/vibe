package com.vibe.protocol.payload;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Payload for SUBSCRIBE (0x08). An optional parent list opts into
 * authoritative reaction state; the original 28-byte form remains valid.
 */
public record SubscribePayload(UUID conversationId, long lastKnownSeq, int limit,
                               List<UUID> reactionParents) {
    public static final int MAX_REACTION_PARENTS = 100;

    public SubscribePayload(UUID conversationId, long lastKnownSeq, int limit) {
        this(conversationId, lastKnownSeq, limit, null);
    }

    public SubscribePayload {
        Objects.requireNonNull(conversationId, "conversationId must not be null");
        if (limit <= 0) limit = 100;
        if (reactionParents != null) {
            reactionParents = List.copyOf(reactionParents);
            if (reactionParents.size() > MAX_REACTION_PARENTS)
                throw new IllegalArgumentException("Too many reaction parents");
        }
    }

    public ByteBuffer encode() {
        int extension = reactionParents == null ? 0 : 2 + 16 * reactionParents.size();
        ByteBuffer buf = ByteBuffer.allocate(28 + extension);
        PayloadCodecUtil.writeUUID(buf, conversationId);
        buf.putLong(lastKnownSeq).putInt(limit);
        if (reactionParents != null) {
            buf.putShort((short) reactionParents.size());
            reactionParents.forEach(id -> PayloadCodecUtil.writeUUID(buf, id));
        }
        buf.flip();
        return buf;
    }

    public static SubscribePayload decode(ByteBuffer src) {
        UUID conversationId = PayloadCodecUtil.readUUID(src);
        long lastKnownSeq = src.getLong();
        int limit = src.getInt();
        if (!src.hasRemaining()) return new SubscribePayload(conversationId, lastKnownSeq, limit);
        if (src.remaining() < 2) throw new IllegalArgumentException("Truncated reaction parents");
        int n = Short.toUnsignedInt(src.getShort());
        if (n > MAX_REACTION_PARENTS || src.remaining() != 16 * n)
            throw new IllegalArgumentException("Invalid reaction parent extension");
        var parents = new java.util.ArrayList<UUID>(n);
        for (int i = 0; i < n; i++) parents.add(PayloadCodecUtil.readUUID(src));
        return new SubscribePayload(conversationId, lastKnownSeq, limit, parents);
    }
}
