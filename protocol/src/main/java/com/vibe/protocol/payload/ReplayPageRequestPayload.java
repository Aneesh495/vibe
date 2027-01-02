package com.vibe.protocol.payload;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.UUID;

/** Bounded replay of visible send rows after an exclusive cursor. */
public record ReplayPageRequestPayload(UUID conversationId, long afterSeq, long watermark, int limit) {
    public static final int MAX_PAGE_SIZE = 100;
    private static final int SIZE = 36;

    public ReplayPageRequestPayload {
        Objects.requireNonNull(conversationId);
        if (afterSeq < 0 || watermark < 0 || (watermark != 0 && afterSeq > watermark)
                || limit < 1 || limit > MAX_PAGE_SIZE)
            throw new IllegalArgumentException("Invalid replay page interval or limit");
    }

    public ByteBuffer encode() {
        var out = ByteBuffer.allocate(SIZE);
        PayloadCodecUtil.writeUUID(out, conversationId);
        out.putLong(afterSeq).putLong(watermark).putInt(limit);
        return out.flip();
    }

    public static ReplayPageRequestPayload decode(ByteBuffer in) {
        if (in.remaining() != SIZE) throw new IllegalArgumentException("Invalid replay page request length");
        return new ReplayPageRequestPayload(PayloadCodecUtil.readUUID(in),
                in.getLong(), in.getLong(), in.getInt());
    }
}
