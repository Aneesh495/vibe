package com.vibe.protocol;

import com.vibe.protocol.payload.*;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PayloadCodecTest {

    @Test
    void testHandshakeRoundtrip() {
        HandshakePayload original = new HandshakePayload(1, "desktop-client", "device-uuid-1234", 0x07);
        ByteBuffer encoded = original.encode();
        HandshakePayload decoded = HandshakePayload.decode(encoded);

        assertThat(decoded.clientVersion()).isEqualTo(original.clientVersion());
        assertThat(decoded.clientId()).isEqualTo(original.clientId());
        assertThat(decoded.deviceId()).isEqualTo(original.deviceId());
        assertThat(decoded.capabilities()).isEqualTo(original.capabilities());
    }

    @Test
    void testHandshakeAckRoundtrip() {
        byte[] salt = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        HandshakeAckPayload original = new HandshakeAckPayload(1, 15000, 16 * 1024 * 1024, 1720000000000L, salt);
        ByteBuffer encoded = original.encode();
        HandshakeAckPayload decoded = HandshakeAckPayload.decode(encoded);

        assertThat(decoded.serverVersion()).isEqualTo(original.serverVersion());
        assertThat(decoded.heartbeatIntervalMs()).isEqualTo(original.heartbeatIntervalMs());
        assertThat(decoded.maxFrameSize()).isEqualTo(original.maxFrameSize());
        assertThat(decoded.serverEpochTimestamp()).isEqualTo(original.serverEpochTimestamp());
        assertThat(decoded.sessionSalt()).isEqualTo(original.sessionSalt());
    }

    @Test
    void testAuthenticateRoundtrip() {
        AuthenticatePayload original = AuthenticatePayload.withPassword("alice", "secretPass!", "device-1");
        ByteBuffer encoded = original.encode();
        AuthenticatePayload decoded = AuthenticatePayload.decode(encoded);

        assertThat(decoded.authMethod()).isEqualTo(AuthenticatePayload.METHOD_PASSWORD);
        assertThat(decoded.username()).isEqualTo("alice");
        assertThat(decoded.credential()).isEqualTo("secretPass!");
        assertThat(decoded.deviceId()).isEqualTo("device-1");
    }

    @Test
    void testAuthResultRoundtrip() {
        AuthResultPayload original = AuthResultPayload.success("user-42", "jwt.token.string", 1800000000000L);
        ByteBuffer encoded = original.encode();
        AuthResultPayload decoded = AuthResultPayload.decode(encoded);

        assertThat(decoded.isSuccess()).isTrue();
        assertThat(decoded.userId()).isEqualTo("user-42");
        assertThat(decoded.token()).isEqualTo("jwt.token.string");
        assertThat(decoded.tokenExpiresAt()).isEqualTo(1800000000000L);
    }

    @Test
    void testCommandRoundtrip() {
        UUID convId = UUID.randomUUID();
        byte[] body = "Hello world!".getBytes(StandardCharsets.UTF_8);
        CommandPayload original = new CommandPayload(CommandType.SEND_MESSAGE, "msg-client-id-99", convId, body);
        ByteBuffer encoded = original.encode();
        CommandPayload decoded = CommandPayload.decode(encoded);

        assertThat(decoded.commandType()).isEqualTo(CommandType.SEND_MESSAGE);
        assertThat(decoded.clientMessageId()).isEqualTo("msg-client-id-99");
        assertThat(decoded.conversationId()).isEqualTo(convId);
        assertThat(decoded.body()).isEqualTo(body);
    }

    @Test
    void testCommandResultRoundtrip() {
        byte[] payload = "Committed data".getBytes(StandardCharsets.UTF_8);
        CommandResultPayload original = CommandResultPayload.success(42L, 1720000000000L, payload);
        ByteBuffer encoded = original.encode();
        CommandResultPayload decoded = CommandResultPayload.decode(encoded);

        assertThat(decoded.isSuccess()).isTrue();
        assertThat(decoded.assignedSeq()).isEqualTo(42L);
        assertThat(decoded.committedTimestamp()).isEqualTo(1720000000000L);
        assertThat(decoded.payload()).isEqualTo(payload);
    }

    @Test
    void testConversationEventRoundtrip() {
        UUID convId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        byte[] payload = "Message body".getBytes(StandardCharsets.UTF_8);
        ConversationEventPayload original = new ConversationEventPayload(
                convId, 100L, eventId, ConversationEventPayload.EVENT_MESSAGE_SENT, "alice", 1720000000000L, payload
        );
        ByteBuffer encoded = original.encode();
        ConversationEventPayload decoded = ConversationEventPayload.decode(encoded);

        assertThat(decoded.conversationId()).isEqualTo(convId);
        assertThat(decoded.seqNumber()).isEqualTo(100L);
        assertThat(decoded.eventId()).isEqualTo(eventId);
        assertThat(decoded.eventType()).isEqualTo(ConversationEventPayload.EVENT_MESSAGE_SENT);
        assertThat(decoded.senderUserId()).isEqualTo("alice");
        assertThat(decoded.payload()).isEqualTo(payload);
    }

    @Test
    void testAttachmentChunkRoundtrip() {
        UUID attachId = UUID.randomUUID();
        byte[] chunk = new byte[]{10, 20, 30, 40, 50};
        AttachmentChunkPayload original = AttachmentChunkPayload.create(attachId, 0, 5, chunk);
        ByteBuffer encoded = original.encode();
        AttachmentChunkPayload decoded = AttachmentChunkPayload.decode(encoded);

        assertThat(decoded.attachmentId()).isEqualTo(attachId);
        assertThat(decoded.chunkIndex()).isEqualTo(0);
        assertThat(decoded.totalChunks()).isEqualTo(5);
        assertThat(decoded.verifyChecksum()).isTrue();
        assertThat(decoded.chunkData()).isEqualTo(chunk);
    }

    @Test
    void testErrorPayloadRoundtrip() {
        ErrorPayload original = ErrorPayload.fromErrorCode(ErrorCode.DOMAIN_USER_BLOCKED, "Cannot contact user");
        ByteBuffer encoded = original.encode();
        ErrorPayload decoded = ErrorPayload.decode(encoded);

        assertThat(decoded.errorCode()).isEqualTo(ErrorCode.DOMAIN_USER_BLOCKED.code());
        assertThat(decoded.resolveErrorCode()).isEqualTo(ErrorCode.DOMAIN_USER_BLOCKED);
        assertThat(decoded.message()).isEqualTo("Cannot contact user");
    }
    @Test
    void extendedSubscribePreservesKnownParentIds() {
        var conv = UUID.randomUUID();
        var parent = UUID.randomUUID();
        var raw = ByteBuffer.allocate(46);
        PayloadCodecUtil.writeUUID(raw, conv);
        raw.putLong(20).putInt(100).putShort((short) 1);
        PayloadCodecUtil.writeUUID(raw, parent);
        raw.flip();
        var decoded = SubscribePayload.decode(raw.duplicate());
        assertThat(decoded.encode()).isEqualTo(raw);
    }
    @Test
    void legacyAndMalformedSubscribeExtensionsAreDistinguished() {
        var conv = UUID.randomUUID();
        var legacy = new SubscribePayload(conv, 4, 10).encode();
        assertThat(legacy.remaining()).isEqualTo(28);
        assertThat(SubscribePayload.decode(legacy).reactionParents()).isNull();
        var optedIn = new SubscribePayload(conv, 4, 10, java.util.List.of()).encode();
        assertThat(optedIn.remaining()).isEqualTo(30);
        assertThat(SubscribePayload.decode(optedIn).reactionParents()).isEmpty();
        var shortParent = ByteBuffer.allocate(30);
        PayloadCodecUtil.writeUUID(shortParent, conv);
        shortParent.putLong(4).putInt(10).putShort((short) 1).flip();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> SubscribePayload.decode(shortParent))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void snapshotOnlySubscribeUsesExplicitWireMode() {
        var conv = UUID.randomUUID();
        var parent = UUID.randomUUID();
        var raw = ByteBuffer.allocate(46);
        PayloadCodecUtil.writeUUID(raw, conv);
        raw.putLong(0).putInt(0).putShort((short) 0x8001);
        PayloadCodecUtil.writeUUID(raw, parent);
        raw.flip();
        assertThat(SubscribePayload.decode(raw.duplicate()).encode()).isEqualTo(raw);
    }

    @Test
    void grantedHandshakeCapabilityRoundTripsWithoutChangingLegacyAck() {
        var legacy = new HandshakeAckPayload(1,15000,1024,7,new byte[]{1,2}).encode();
        var extended = ByteBuffer.allocate(legacy.remaining()+4);
        extended.put(legacy.duplicate()).putInt(0x100).flip();
        assertThat(HandshakeAckPayload.decode(legacy.duplicate()).encode()).isEqualTo(legacy);
        assertThat(HandshakeAckPayload.decode(extended.duplicate()).encode()).isEqualTo(extended);
    }

    @Test
    void snapshotOnlyRejectsInvalidReplayFieldsAndParentCounts() {
        var conv = UUID.randomUUID();
        var parent = UUID.randomUUID();
        for (int count : new int[]{0x8000,0x8101,0x8065}) {
            var raw=ByteBuffer.allocate(30);
            PayloadCodecUtil.writeUUID(raw,conv);
            raw.putLong(0).putInt(0).putShort((short)count).flip();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> SubscribePayload.decode(raw))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (long seq : new long[]{1,42}) {
            var raw=ByteBuffer.allocate(46);
            PayloadCodecUtil.writeUUID(raw,conv);
            raw.putLong(seq).putInt(0).putShort((short)0x8001);
            PayloadCodecUtil.writeUUID(raw,parent);
            raw.flip();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> SubscribePayload.decode(raw))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                new SubscribePayload(conv,0,1,java.util.List.of(parent),true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void selectedContentSnapshotMatchesSharedWireFixture() {
        var conv = UUID.fromString("f2345678-1234-1234-fedc-123456789abc");
        var parent = UUID.fromString("00000000-0000-4000-8000-000000000003");
        var reply = UUID.fromString("00000000-0000-4000-8000-000000000004");
        var hex = java.util.HexFormat.of().parseHex(
                "f234567812341234fedc123456789abc00000000000040008000000000000003000000000000000a0000000000000014000000000000003200000000000004d20005616c6963650005616c6963650100000000000040008000000000000004000006cf80f09f9982");
        var expected = ByteBuffer.wrap(hex);
        var original = new ContentSnapshotPayload(conv,parent,10,20,50,"alice","alice",reply,1234,false,"π🙂");
        assertThat(original.encode()).isEqualTo(expected);
        assertThat(ContentSnapshotPayload.decode(expected.duplicate())).isEqualTo(original);
        var request = new ContentSnapshotRequestPayload(conv,parent);
        assertThat(request.encode()).isEqualTo(ByteBuffer.wrap(java.util.Arrays.copyOf(hex,32)));
    }
    @Test
    void replayPageCodecsUseFixedCanonicalIntervalsAndRejectMalformedResults() {
        UUID conv = new UUID(0,1);
        var request = new ReplayPageRequestPayload(conv,5,10,100);
        assertThat(request.encode()).isEqualTo(ByteBuffer.wrap(java.util.HexFormat.of().parseHex(
                "000000000000000000000000000000010000000000000005000000000000000a00000064")));
        assertThat(ReplayPageRequestPayload.decode(request.encode())).isEqualTo(request);
        var result = new ReplayPageResultPayload(conv,5,10,9,2,true);
        assertThat(ReplayPageResultPayload.decode(result.encode())).isEqualTo(result);
        assertThat(result.encode()).isEqualTo(ByteBuffer.wrap(java.util.HexFormat.of().parseHex(
                "000000000000000000000000000000010000000000000005000000000000000a00000000000000090000000201")));
        for (int len : new int[]{0,35,37}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> ReplayPageRequestPayload.decode(ByteBuffer.allocate(len)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (int len : new int[]{0,44,46}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> ReplayPageResultPayload.decode(ByteBuffer.allocate(len)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var badFlag=result.encode();
        badFlag.put(44,(byte)2);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ReplayPageResultPayload.decode(badFlag))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReplayPageRequestPayload(conv,0,0,101))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReplayPageRequestPayload(conv,9,8,1))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReplayPageResultPayload(conv,5,10,5,0,true))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReplayPageResultPayload(conv,5,10,10,1,true))
                .isInstanceOf(IllegalArgumentException.class);
    }


    @Test
    void replayRowVersionAndSectionsAreCanonical() {
        UUID conv = new UUID(1,2), message = new UUID(3,4), reply = new UUID(5,6);
        var body = ByteBuffer.allocate(16 + 2 + 1 + 2 + 6 + 1 + 1 + 16);
        PayloadCodecUtil.writeUUID(body, message);
        PayloadCodecUtil.writeString(body, "c");
        PayloadCodecUtil.writeString(body, "Edited");
        body.put((byte) 0).put((byte) 1);
        PayloadCodecUtil.writeUUID(body, reply);
        var send = new ConversationEventPayload(conv,7,new UUID(8,9),
                ConversationEventPayload.EVENT_MESSAGE_SENT,"alice",10,body.array());
        var mutation = new ContentSnapshotPayload(conv,message,7,11,12,"alice","alice",reply,13,false,"Edited");
        String digest = "v1:" + "ab".repeat(32);
        var row = new ReplayPageRowPayload(send,mutation,digest);
        var encoded = row.encode();
        assertThat(encoded.get(0)).isEqualTo((byte)1);
        assertThat(encoded.getInt(1)).isEqualTo(send.encode().remaining());
        assertThat(encoded.get(5 + send.encode().remaining() + 4 + mutation.encode().remaining())).isEqualTo((byte)1);
        var decoded = ReplayPageRowPayload.decode(encoded.duplicate());
        assertThat(decoded.send().encode()).isEqualTo(send.encode());
        assertThat(decoded.mutation()).isEqualTo(mutation);
        assertThat(decoded.originalSendDigest()).isEqualTo(digest);
        var unknown = ReplayPageRowPayload.decode(new ReplayPageRowPayload(send,mutation,null).encode());
        assertThat(unknown.originalSendDigest()).isNull();

        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        for (int length = 0; length < bytes.length; length++) {
            int n = length;
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    ReplayPageRowPayload.decode(ByteBuffer.wrap(java.util.Arrays.copyOf(bytes,n))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var trailing = ByteBuffer.allocate(bytes.length+1).put(bytes).put((byte)0).flip();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ReplayPageRowPayload.decode(trailing))
                .isInstanceOf(IllegalArgumentException.class);
        var badVersion = ByteBuffer.wrap(bytes.clone()); badVersion.put(0,(byte)2);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ReplayPageRowPayload.decode(badVersion))
                .isInstanceOf(IllegalArgumentException.class);
        var mismatched = new ContentSnapshotPayload(conv,new UUID(99,0),7,11,12,"alice","alice",reply,13,false,"Edited");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReplayPageRowPayload(send,mismatched,digest))
                .isInstanceOf(IllegalArgumentException.class);
        var forgedEdit = new ContentSnapshotPayload(conv,message,7,11,12,"alice","bob",reply,13,false,"Edited");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReplayPageRowPayload(send,forgedEdit,digest))
                .isInstanceOf(IllegalArgumentException.class);
        var forgedDeletion = new ContentSnapshotPayload(conv,message,7,11,12,"alice","bob",reply,13,true,"");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReplayPageRowPayload(send,forgedDeletion,digest))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
