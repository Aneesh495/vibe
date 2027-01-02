package com.vibe.protocol.payload;

import com.vibe.protocol.ProtocolConstants;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Versioned replay page row. The embedded send is the current presentation,
 * while the optional original-send digest is an identity comparison value.
 * It must not be interpreted as a signature or a delivery acknowledgement.
 */
public record ReplayPageRowPayload(ConversationEventPayload send,
                                  ContentSnapshotPayload mutation,
                                  String originalSendDigest) {
    private static final byte VERSION = 1;
    private static final int DIGEST_BYTES = 32;

    public ReplayPageRowPayload {
        Objects.requireNonNull(send);
        if (send.eventType() != ConversationEventPayload.EVENT_MESSAGE_SENT
                || send.seqNumber() <= 0 || send.senderUserId().isBlank()) {
            throw new IllegalArgumentException("Invalid replay send identity");
        }
        send = copySend(send);
        validateBody(send, mutation);
        if (originalSendDigest != null && !originalSendDigest.matches("v1:[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid original-send digest");
        }
    }

    private static ConversationEventPayload copySend(ConversationEventPayload event) {
        return new ConversationEventPayload(event.conversationId(), event.seqNumber(), event.eventId(),
                event.eventType(), event.senderUserId(), event.timestamp(), event.payload().clone());
    }

    @Override public ConversationEventPayload send() {
        return copySend(send);
    }

    private static String strictText(ByteBuffer input) {
        int count = Short.toUnsignedInt(input.getShort());
        if (count > input.remaining()) throw new IllegalArgumentException("Truncated replay text");
        ByteBuffer slice = input.slice();
        slice.limit(count);
        input.position(input.position() + count);
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(slice).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Invalid replay UTF-8", e);
        }
    }

    private static boolean flag(ByteBuffer input) {
        int code = Byte.toUnsignedInt(input.get());
        if (code > 1) throw new IllegalArgumentException("Invalid replay flag");
        return code == 1;
    }

    // Canonical version-1 send body. It always contains both presence flags.
    private static void validateBody(ConversationEventPayload event, ContentSnapshotPayload mutation) {
        try {
            var body = ByteBuffer.wrap(event.payload());
            UUID messageId = PayloadCodecUtil.readUUID(body);
            strictText(body); // client message identity
            String content = strictText(body);
            if (flag(body)) {
                PayloadCodecUtil.readUUID(body);
                strictText(body); // attachment name
                strictText(body); // media type
                body.getLong();
                body.getInt();
                flag(body);
            }
            UUID reply = flag(body) ? PayloadCodecUtil.readUUID(body) : null;
            if (body.hasRemaining()) throw new IllegalArgumentException("Trailing replay send bytes");
            if (mutation != null && (!mutation.conversationId().equals(event.conversationId())
                    || !mutation.messageId().equals(messageId) || mutation.sendSeq() != event.seqNumber()
                    || !mutation.senderUserId().equals(event.senderUserId())
                    || !Objects.equals(mutation.replyToMessageId(), reply)
                    || (!mutation.deleted() && !mutation.mutationActorUserId().equals(event.senderUserId()))
                    || !content.equals(mutation.deleted() ? "[Message deleted]" : mutation.content()))) {
                throw new IllegalArgumentException("Replay mutation does not match send");
            }
        } catch (BufferUnderflowException e) {
            throw new IllegalArgumentException("Truncated replay send", e);
        }
    }

    public ByteBuffer encode() {
        ByteBuffer event = send.encode();
        ByteBuffer snapshot = mutation == null ? ByteBuffer.allocate(0) : mutation.encode();
        int size = 1 + 4 + event.remaining() + 4 + snapshot.remaining() + 1
                + (originalSendDigest == null ? 0 : DIGEST_BYTES);
        if (size > ProtocolConstants.MAX_PAYLOAD_LENGTH) throw new IllegalArgumentException("Replay row exceeds limit");
        ByteBuffer out = ByteBuffer.allocate(size);
        out.put(VERSION).putInt(event.remaining()).put(event)
                .putInt(snapshot.remaining()).put(snapshot).put((byte) (originalSendDigest == null ? 0 : 1));
        if (originalSendDigest != null) out.put(HexFormat.of().parseHex(originalSendDigest.substring(3)));
        return out.flip();
    }

    private static ByteBuffer section(ByteBuffer input, int max) {
        int size = input.getInt();
        if (size < 0 || size > max || input.remaining() < size) {
            throw new IllegalArgumentException("Invalid replay row section length");
        }
        ByteBuffer section = input.slice();
        section.limit(size);
        input.position(input.position() + size);
        return section;
    }

    public static ReplayPageRowPayload decode(ByteBuffer input) {
        if (input.remaining() > ProtocolConstants.MAX_PAYLOAD_LENGTH)
            throw new IllegalArgumentException("Replay row exceeds limit");
        try {
            if (input.get() != VERSION) throw new IllegalArgumentException("Unsupported replay row version");
            ByteBuffer eventBytes = section(input, ProtocolConstants.MAX_PAYLOAD_LENGTH);
            ConversationEventPayload event = ConversationEventPayload.decode(eventBytes.duplicate());
            // Reject noncanonical outer text or trailing bytes without changing legacy codecs.
            if (!event.encode().equals(eventBytes)) throw new IllegalArgumentException("Noncanonical replay send");
            ByteBuffer mutationBytes = section(input, ContentSnapshotPayload.MAX_BYTES);
            ContentSnapshotPayload mutation = mutationBytes.hasRemaining()
                    ? ContentSnapshotPayload.decode(mutationBytes) : null;
            String digest = null;
            if (flag(input)) {
                byte[] bytes = new byte[DIGEST_BYTES];
                input.get(bytes);
                digest = "v1:" + HexFormat.of().formatHex(bytes);
            }
            if (input.hasRemaining()) throw new IllegalArgumentException("Trailing replay row bytes");
            return new ReplayPageRowPayload(event, mutation, digest);
        } catch (BufferUnderflowException e) {
            throw new IllegalArgumentException("Truncated replay row", e);
        }
    }
}
