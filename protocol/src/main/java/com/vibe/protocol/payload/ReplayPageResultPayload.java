package com.vibe.protocol.payload;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.UUID;

/** Terminal receipt for the correlated replay events, not a delivery acknowledgement. */
public record ReplayPageResultPayload(UUID conversationId, long afterSeq, long watermark,
                                      long nextAfterSeq, int count, boolean hasMore) {
    private static final int SIZE = 45;

    public ReplayPageResultPayload {
        Objects.requireNonNull(conversationId);
        if (afterSeq < 0 || nextAfterSeq < afterSeq || watermark < nextAfterSeq
                || count < 0 || count > ReplayPageRequestPayload.MAX_PAGE_SIZE || (long) count > nextAfterSeq - afterSeq
                || (count == 0 && (nextAfterSeq != afterSeq || hasMore))
                || (count > 0 && nextAfterSeq == afterSeq)
                || (hasMore && nextAfterSeq >= watermark))
            throw new IllegalArgumentException("Invalid replay page result");
    }

    public ByteBuffer encode() {
        var out = ByteBuffer.allocate(SIZE);
        PayloadCodecUtil.writeUUID(out, conversationId);
        out.putLong(afterSeq).putLong(watermark).putLong(nextAfterSeq).putInt(count)
                .put((byte) (hasMore ? 1 : 0));
        return out.flip();
    }

    public static ReplayPageResultPayload decode(ByteBuffer in) {
        if (in.remaining() != SIZE) throw new IllegalArgumentException("Invalid replay page result length");
        UUID conversation = PayloadCodecUtil.readUUID(in);
        long after = in.getLong(), watermark = in.getLong(), next = in.getLong();
        int count = in.getInt();
        byte more = in.get();
        if (more != 0 && more != 1) throw new IllegalArgumentException("Invalid replay page continuation flag");
        return new ReplayPageResultPayload(conversation, after, watermark, next, count, more == 1);
    }
}
