package com.vibe.protocol.payload;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/** Authoritative content state for one known message; never a delivery cursor. */
public record ContentSnapshotPayload(
        UUID conversationId, UUID messageId, long sendSeq, long mutationSeq, long watermark,
        String senderUserId, String mutationActorUserId, UUID replyToMessageId,
        long editedAt, boolean deleted, String content) {
    public static final int MAX_BYTES = 65536;

    public ContentSnapshotPayload {
        Objects.requireNonNull(conversationId);
        Objects.requireNonNull(messageId);
        Objects.requireNonNull(senderUserId);
        Objects.requireNonNull(mutationActorUserId);
        Objects.requireNonNull(content);
        if (sendSeq <= 0 || mutationSeq <= sendSeq || watermark < mutationSeq ||
                senderUserId.isBlank() || mutationActorUserId.isBlank() || (deleted && !content.isEmpty())) {
            throw new IllegalArgumentException("Invalid content snapshot identity");
        }
        if (size(senderUserId, mutationActorUserId, replyToMessageId, content) > MAX_BYTES) {
            throw new IllegalArgumentException("Content snapshot exceeds frame limit");
        }
    }

    private static int size(String sender, String actor, UUID reply, String content) {
        return 66 + (reply == null ? 0 : 16) +
                PayloadCodecUtil.stringByteLength(sender) +
                PayloadCodecUtil.stringByteLength(actor) + PayloadCodecUtil.stringByteLength(content);
    }

    public ByteBuffer encode() {
        ByteBuffer dst = ByteBuffer.allocate(size(senderUserId, mutationActorUserId, replyToMessageId, content));
        PayloadCodecUtil.writeUUID(dst, conversationId);
        PayloadCodecUtil.writeUUID(dst, messageId);
        dst.putLong(sendSeq).putLong(mutationSeq).putLong(watermark).putLong(editedAt);
        PayloadCodecUtil.writeString(dst, senderUserId);
        PayloadCodecUtil.writeString(dst, mutationActorUserId);
        dst.put((byte) (replyToMessageId == null ? 0 : 1));
        if (replyToMessageId != null) PayloadCodecUtil.writeUUID(dst, replyToMessageId);
        dst.put((byte) (deleted ? 1 : 0));
        PayloadCodecUtil.writeString(dst, content);
        return dst.flip();
    }

    private static boolean flag(ByteBuffer src) {
        int value = Byte.toUnsignedInt(src.get());
        if (value > 1) throw new IllegalArgumentException("Invalid content snapshot flag");
        return value == 1;
    }

    private static String strictText(ByteBuffer src) {
        int length = Short.toUnsignedInt(src.getShort());
        if (src.remaining() < length) throw new IllegalArgumentException("Truncated content snapshot text");
        ByteBuffer text = src.slice();
        text.limit(length);
        src.position(src.position() + length);
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(text).toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Invalid snapshot UTF-8", ex);
        }
    }

    public static ContentSnapshotPayload decode(ByteBuffer src) {
        if (src.remaining() > MAX_BYTES) throw new IllegalArgumentException("Content snapshot exceeds frame limit");
        UUID conversation = PayloadCodecUtil.readUUID(src);
        UUID parent = PayloadCodecUtil.readUUID(src);
        long send = src.getLong(), mutation = src.getLong(), watermark = src.getLong(), edited = src.getLong();
        String sender = strictText(src), actor = strictText(src);
        UUID reply = flag(src) ? PayloadCodecUtil.readUUID(src) : null;
        boolean deleted = flag(src);
        String content = strictText(src);
        if (src.hasRemaining()) throw new IllegalArgumentException("Trailing content snapshot bytes");
        return new ContentSnapshotPayload(conversation, parent, send, mutation, watermark, sender, actor,
                reply, edited, deleted, content);
    }
}
