package com.vibe.protocol.payload;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.UUID;

/** Requests the current committed content of one already known parent. */
public record ContentSnapshotRequestPayload(UUID conversationId, UUID messageId) {
    public ContentSnapshotRequestPayload {
        Objects.requireNonNull(conversationId);
        Objects.requireNonNull(messageId);
    }

    public ByteBuffer encode() {
        ByteBuffer buf = ByteBuffer.allocate(32);
        PayloadCodecUtil.writeUUID(buf, conversationId);
        PayloadCodecUtil.writeUUID(buf, messageId);
        return buf.flip();
    }

    public static ContentSnapshotRequestPayload decode(ByteBuffer src) {
        if (src.remaining() != 32) throw new IllegalArgumentException("Invalid content snapshot request size");
        return new ContentSnapshotRequestPayload(PayloadCodecUtil.readUUID(src), PayloadCodecUtil.readUUID(src));
    }
}
