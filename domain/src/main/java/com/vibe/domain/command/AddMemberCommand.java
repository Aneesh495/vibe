package com.vibe.domain.command;

import com.vibe.domain.entity.MemberRole;
import com.vibe.protocol.payload.CommandType;
import com.vibe.protocol.payload.PayloadCodecUtil;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.UUID;

public record AddMemberCommand(
        UUID commandId,
        long timestamp,
        String callerUserId,
        String callerDeviceId,
        String clientMessageId,
        UUID conversationId,
        String targetUserId,
        MemberRole role,
        boolean strictRoleHierarchy
) implements DomainCommand {

    public AddMemberCommand(UUID commandId, long timestamp, String callerUserId,
                            String callerDeviceId, String clientMessageId,
                            UUID conversationId, String targetUserId, MemberRole role) {
        this(commandId, timestamp, callerUserId, callerDeviceId, clientMessageId,
                conversationId, targetUserId, role, true);
    }

    /** Only historical durable decoding can retain the legacy policy. */
    public AddMemberCommand forSubmission() {
        return strictRoleHierarchy ? this : new AddMemberCommand(commandId, timestamp,
                callerUserId, callerDeviceId, clientMessageId, conversationId, targetUserId, role);
    }

    public AddMemberCommand {
        Objects.requireNonNull(commandId, "commandId must not be null");
        Objects.requireNonNull(callerUserId, "callerUserId must not be null");
        Objects.requireNonNull(conversationId, "conversationId must not be null");
        Objects.requireNonNull(targetUserId, "targetUserId must not be null");
        Objects.requireNonNull(role, "role must not be null");
        callerDeviceId = callerDeviceId != null ? callerDeviceId : "";
        clientMessageId = clientMessageId != null ? clientMessageId : "";
    }

    @Override
    public CommandType type() {
        return CommandType.ADD_MEMBER;
    }

    @Override
    public int contentHash() {
        return Objects.hash(conversationId, targetUserId, role);
    }

    @Override
    public ByteBuffer encode() {
        int size = 2 + 16 + 8
                + PayloadCodecUtil.stringByteLength(callerUserId)
                + PayloadCodecUtil.stringByteLength(callerDeviceId)
                + PayloadCodecUtil.stringByteLength(clientMessageId)
                + 16
                + PayloadCodecUtil.stringByteLength(targetUserId)
                + 1; // role ordinal
        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.putShort(type().code());
        PayloadCodecUtil.writeUUID(buf, commandId);
        buf.putLong(timestamp);
        PayloadCodecUtil.writeString(buf, callerUserId);
        PayloadCodecUtil.writeString(buf, callerDeviceId);
        PayloadCodecUtil.writeString(buf, clientMessageId);
        PayloadCodecUtil.writeUUID(buf, conversationId);
        PayloadCodecUtil.writeString(buf, targetUserId);
        buf.put((byte) role.ordinal());
        buf.flip();
        return buf;
    }

    public static AddMemberCommand decode(ByteBuffer src) {
        return decodeBody(src, false);
    }

    static AddMemberCommand decodeDurable(ByteBuffer src) {
        return decodeBody(src, true);
    }

    private static AddMemberCommand decodeBody(ByteBuffer src, boolean durable) {
        UUID commandId = PayloadCodecUtil.readUUID(src);
        long timestamp = src.getLong();
        String callerUserId = PayloadCodecUtil.readString(src);
        String callerDeviceId = PayloadCodecUtil.readString(src);
        String clientMessageId = PayloadCodecUtil.readString(src);
        UUID conversationId = PayloadCodecUtil.readUUID(src);
        String targetUserId = PayloadCodecUtil.readString(src);
        MemberRole role = MemberRole.values()[src.get()];
        // Public command bytes remain unchanged. The durable-only suffix is
        // assigned by the persistence adapter, never by a network caller.
        boolean strict = !durable;
        if (durable && src.remaining() == Integer.BYTES) {
            if (src.getInt() != DomainCommandCodec.MEMBER_ROLE_POLICY_V2) {
                throw new IllegalArgumentException("Unknown durable role policy version");
            }
            strict = true;
        }
        if (src.hasRemaining()) {
            throw new IllegalArgumentException("Unexpected membership command suffix");
        }
        return new AddMemberCommand(
                commandId, timestamp, callerUserId, callerDeviceId, clientMessageId,
                conversationId, targetUserId, role, strict
        );
    }
}
