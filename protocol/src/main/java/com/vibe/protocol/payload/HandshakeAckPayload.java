package com.vibe.protocol.payload;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Payload for HANDSHAKE_ACK frame (0x02).
 */
public record HandshakeAckPayload(
        int serverVersion,
        int heartbeatIntervalMs,
        int maxFrameSize,
        long serverEpochTimestamp,
        byte[] sessionSalt,
        int grantedCapabilities
) {

    public static final int CAP_SELECTED_REACTION_SNAPSHOT = 0x100;
    public static final int CAP_SELECTED_REACTION_RECEIPT = 0x200;
    public static final int CAP_SELECTED_CONTENT_SNAPSHOT = 0x400;
    public static final int CAP_REPLAY_CONTENT = 0x800;
    public static final int CAP_REPLAY_PAGE = 0x1000;
    public static final int CAP_REPLAY_PAGE_IDENTITY = 0x2000;

    public static boolean hasReplayPageIdentity(int capabilities) {
        int required = CAP_REPLAY_PAGE | CAP_REPLAY_CONTENT | CAP_REPLAY_PAGE_IDENTITY;
        return (capabilities & required) == required;
    }

    public HandshakeAckPayload(int serverVersion, int heartbeatIntervalMs, int maxFrameSize,
                               long serverEpochTimestamp, byte[] sessionSalt) {
        this(serverVersion, heartbeatIntervalMs, maxFrameSize, serverEpochTimestamp, sessionSalt, 0);
    }

    public HandshakeAckPayload {
        Objects.requireNonNull(sessionSalt, "sessionSalt must not be null");
    }

    public ByteBuffer encode() {
        int size = 4 + 4 + 4 + 8 + PayloadCodecUtil.shortBytesLength(sessionSalt)
                + (grantedCapabilities == 0 ? 0 : 4);
        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.putInt(serverVersion);
        buf.putInt(heartbeatIntervalMs);
        buf.putInt(maxFrameSize);
        buf.putLong(serverEpochTimestamp);
        PayloadCodecUtil.writeShortBytes(buf, sessionSalt);
        if (grantedCapabilities != 0) buf.putInt(grantedCapabilities);
        buf.flip();
        return buf;
    }

    public static HandshakeAckPayload decode(ByteBuffer src) {
        int serverVersion = src.getInt();
        int heartbeatIntervalMs = src.getInt();
        int maxFrameSize = src.getInt();
        long serverEpochTimestamp = src.getLong();
        byte[] sessionSalt = PayloadCodecUtil.readShortBytes(src);
        if (src.remaining() != 0 && src.remaining() != 4)
            throw new IllegalArgumentException("Invalid handshake capability extension");
        int granted = src.hasRemaining() ? src.getInt() : 0;
        return new HandshakeAckPayload(serverVersion, heartbeatIntervalMs, maxFrameSize,
                serverEpochTimestamp, sessionSalt, granted);
    }
}
