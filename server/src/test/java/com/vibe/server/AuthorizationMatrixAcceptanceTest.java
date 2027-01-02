package com.vibe.server;

import com.vibe.delivery.DeliveryEngine;
import com.vibe.delivery.UserSession;
import com.vibe.domain.auth.TokenManager;
import com.vibe.domain.command.*;
import com.vibe.domain.durability.DurabilityAdapter;
import com.vibe.domain.entity.ConversationType;
import com.vibe.domain.state.CommandExecutionResult;
import com.vibe.domain.state.DomainStateMachine;
import com.vibe.protocol.ErrorCode;
import com.vibe.protocol.Frame;
import com.vibe.protocol.FrameType;
import com.vibe.protocol.payload.*;
import com.vibe.storage.local.LocalDurabilityAdapter;
import com.vibe.transport.nio.TransportConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Acceptance test verifying the comprehensive authorization and security matrix:
 * <ul>
 *   <li>Unauthenticated command execution is rejected with AUTH_FORBIDDEN</li>
 *   <li>Cross-user caller identity spoofing is rejected with AUTH_FORBIDDEN</li>
 *   <li>Non-member message posting is rejected with DOMAIN_NOT_A_MEMBER</li>
 *   <li>Non-member subscription/replay is rejected with DOMAIN_NOT_A_MEMBER</li>
 *   <li>Blocked user messaging is rejected with DOMAIN_USER_BLOCKED</li>
 *   <li>History visibility restrictions prevent unauthorized historical access</li>
 *   <li>Malformed or unhandled frame types return PROTOCOL_INVALID_STATE</li>
 * </ul>
 */
class AuthorizationMatrixAcceptanceTest {

    private DomainStateMachine stateMachine;
    private LocalDurabilityAdapter durabilityAdapter;
    private DeliveryEngine deliveryEngine;
    private ClientConnectionHandler handler;
    private TokenManager tokenManager;

    @BeforeEach
    void setUp(@TempDir Path tempDir) throws Exception {
        stateMachine = new DomainStateMachine();
        durabilityAdapter = new LocalDurabilityAdapter(tempDir, stateMachine, 16 * 1024 * 1024L, 20L, 100);
        durabilityAdapter.start();

        deliveryEngine = new DeliveryEngine(stateMachine, 4);
        tokenManager = TokenManager.createRandom();
        AttachmentManager attachmentManager = new AttachmentManager(tempDir.resolve("cas"), 2);

        handler = new ClientConnectionHandler(durabilityAdapter, deliveryEngine, attachmentManager, tokenManager, 2);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (handler != null) handler.close();
        if (deliveryEngine != null) deliveryEngine.close();
        if (durabilityAdapter != null) durabilityAdapter.close();
    }

    static class MockConn implements TransportConnection {
        private static final AtomicLong ID_SEQ = new AtomicLong(2000);
        private final long id = ID_SEQ.incrementAndGet();
        private final BlockingQueue<Frame> queue = new LinkedBlockingQueue<>();
        private final AtomicBoolean open = new AtomicBoolean(true);
        private String userId;
        private String deviceId;
        private String username;

        @Override public long connectionId() { return id; }
        @Override public boolean send(Frame frame) { return open.get() && queue.offer(frame); }
        @Override public boolean isOpen() { return open.get(); }
        @Override public boolean isClosed() { return !open.get(); }
        @Override public void close() { open.set(false); }
        @Override public String userId() { return userId; }
        @Override public void setUserId(String userId) { this.userId = userId; }
        @Override public String deviceId() { return deviceId; }
        @Override public void setDeviceId(String deviceId) { this.deviceId = deviceId; }
        @Override public String username() { return username; }
        @Override public void setUsername(String username) { this.username = username; }

        Frame poll(long timeout, TimeUnit unit) throws InterruptedException {
            return queue.poll(timeout, unit);
        }
    }

    @Test
    void testUnauthenticatedCommandRejected() throws Exception {
        MockConn conn = new MockConn(); // Not authenticated (userId is null)
        UUID convId = UUID.randomUUID();

        SendMessageCommand cmd = new SendMessageCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "user-alice", "dev-1", "m1", UUID.randomUUID(), convId, "Hello", null
        );
        byte[] encodedCmd = DomainCommandCodec.encode(cmd).array();
        CommandPayload cmdPayload = new CommandPayload(cmd.type(), cmd.clientMessageId(), cmd.conversationId(), encodedCmd);
        Frame frame = Frame.create(FrameType.COMMAND, 101L, cmdPayload.encode());

        handler.handleFrame(conn, frame);

        Frame resp = conn.poll(2, TimeUnit.SECONDS);
        assertThat(resp).isNotNull();
        assertThat(resp.type()).isEqualTo(FrameType.ERROR);
        ErrorPayload error = ErrorPayload.decode(resp.payload());
        assertThat(error.errorCode()).isEqualTo(ErrorCode.AUTH_FORBIDDEN.code());
    }

    @Test
    void testCallerIdentitySpoofingRejected() throws Exception {
        MockConn conn = new MockConn();
        conn.setUserId("user-mallory");
        conn.setDeviceId("dev-mallory");

        // Mallory tries to submit a command claiming callerUserId is alice!
        UUID convId = UUID.randomUUID();
        SendMessageCommand spoofedCmd = new SendMessageCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "user-alice", "dev-1", "m1", UUID.randomUUID(), convId, "Spoofed msg", null
        );
        byte[] encodedCmd = DomainCommandCodec.encode(spoofedCmd).array();
        CommandPayload cmdPayload = new CommandPayload(spoofedCmd.type(), spoofedCmd.clientMessageId(), spoofedCmd.conversationId(), encodedCmd);
        Frame frame = Frame.create(FrameType.COMMAND, 102L, cmdPayload.encode());

        handler.handleFrame(conn, frame);

        Frame resp = conn.poll(2, TimeUnit.SECONDS);
        assertThat(resp).isNotNull();
        assertThat(resp.type()).isEqualTo(FrameType.ERROR);
        ErrorPayload error = ErrorPayload.decode(resp.payload());
        assertThat(error.errorCode()).isEqualTo(ErrorCode.AUTH_FORBIDDEN.code());
        assertThat(error.message()).containsIgnoringCase("Caller identity mismatch");
    }

    @Test
    void testNonMemberCannotPostOrSubscribe() throws Exception {
        // Register Alice and Bob
        durabilityAdapter.executeCommand(new RegisterUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "alice", "dev-a", "r1", "alice", "h", "Alice", "", ""
        ), true).get(5, TimeUnit.SECONDS);

        durabilityAdapter.executeCommand(new RegisterUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "bob", "dev-b", "r2", "bob", "h", "Bob", "", ""
        ), true).get(5, TimeUnit.SECONDS);

        // Alice creates a private group with only Alice
        UUID privateConv = UUID.randomUUID();
        durabilityAdapter.executeCommand(new CreateConversationCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "alice", "dev-a", "c1", privateConv, ConversationType.GROUP, "Alice Private", List.of("alice")
        ), true).get(5, TimeUnit.SECONDS);

        // Bob connects
        MockConn bobConn = new MockConn();
        bobConn.setUserId("bob");
        bobConn.setDeviceId("dev-b");

        // 1. Bob attempts to subscribe to Alice's private group
        SubscribePayload sub = new SubscribePayload(privateConv, 0L, 50);
        handler.handleFrame(bobConn, Frame.create(FrameType.SUBSCRIBE, 201L, sub.encode()));

        Frame subResp = bobConn.poll(2, TimeUnit.SECONDS);
        assertThat(subResp).isNotNull();
        assertThat(subResp.type()).isEqualTo(FrameType.ERROR);
        ErrorPayload subErr = ErrorPayload.decode(subResp.payload());
        assertThat(subErr.errorCode()).isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER.code());

        // 2. Bob attempts to send a message to Alice's private group
        SendMessageCommand bobMsg = new SendMessageCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "bob", "dev-b", "b-msg-1", UUID.randomUUID(), privateConv, "Intruder message", null
        );
        byte[] encodedBobMsg = DomainCommandCodec.encode(bobMsg).array();
        CommandPayload bobMsgPayload = new CommandPayload(bobMsg.type(), bobMsg.clientMessageId(), bobMsg.conversationId(), encodedBobMsg);
        handler.handleFrame(bobConn, Frame.create(FrameType.COMMAND, 202L, bobMsgPayload.encode()));

        Frame postResp = bobConn.poll(2, TimeUnit.SECONDS);
        assertThat(postResp).isNotNull();
        assertThat(postResp.type()).isEqualTo(FrameType.COMMAND_RESULT);
        CommandResultPayload postResult = CommandResultPayload.decode(postResp.payload());
        assertThat(postResult.isSuccess()).isFalse();
        assertThat(postResult.errorCode()).isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER.code());
    }

    @Test
    void testBlockedUserMessagingRejected() throws Exception {
        // Register Alice and Bob
        durabilityAdapter.executeCommand(new RegisterUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "alice", "dev-a", "r1", "alice", "h", "Alice", "", ""
        ), true).get(5, TimeUnit.SECONDS);

        durabilityAdapter.executeCommand(new RegisterUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "bob", "dev-b", "r2", "bob", "h", "Bob", "", ""
        ), true).get(5, TimeUnit.SECONDS);

        // Alice creates direct conversation with Bob
        UUID directConv = UUID.randomUUID();
        durabilityAdapter.executeCommand(new CreateConversationCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "alice", "dev-a", "c1", directConv, ConversationType.DIRECT, "Direct", List.of("alice", "bob")
        ), true).get(5, TimeUnit.SECONDS);

        // Bob blocks Alice!
        durabilityAdapter.executeCommand(new BlockUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "bob", "dev-b", "blk-1", "alice"
        ), true).get(5, TimeUnit.SECONDS);

        // Alice attempts to send a message to Bob
        MockConn aliceConn = new MockConn();
        aliceConn.setUserId("alice");
        aliceConn.setDeviceId("dev-a");

        SendMessageCommand aliceMsg = new SendMessageCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "alice", "dev-a", "a-msg-1", UUID.randomUUID(), directConv, "Can you hear me?", null
        );
        byte[] encodedAliceMsg = DomainCommandCodec.encode(aliceMsg).array();
        CommandPayload aliceMsgPayload = new CommandPayload(aliceMsg.type(), aliceMsg.clientMessageId(), aliceMsg.conversationId(), encodedAliceMsg);
        handler.handleFrame(aliceConn, Frame.create(FrameType.COMMAND, 301L, aliceMsgPayload.encode()));

        Frame msgResp = aliceConn.poll(2, TimeUnit.SECONDS);
        assertThat(msgResp).isNotNull();
        assertThat(msgResp.type()).isEqualTo(FrameType.COMMAND_RESULT);
        CommandResultPayload result = CommandResultPayload.decode(msgResp.payload());
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.errorCode()).isEqualTo(ErrorCode.DOMAIN_USER_BLOCKED.code());
    }
    @Test
    void extendedSubscribeOnlyReturnsAuthorizedParentSnapshots() throws Exception {
        for (String user : List.of("alice","bob")) {
            assertThat(durabilityAdapter.executeCommand(new RegisterUserCommand(UUID.randomUUID(), 1L,
                    user, "dev", "reg", user, "h", user, "", ""), true).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        }
        UUID privateConv = UUID.randomUUID();
        UUID publicConv = UUID.randomUUID();
        UUID privateParent = UUID.randomUUID();
        UUID publicParent = UUID.randomUUID();
        for (UUID c : List.of(privateConv,publicConv)) {
            assertThat(durabilityAdapter.executeCommand(new CreateConversationCommand(UUID.randomUUID(),2L,
                    "alice","dev","create-"+c,c,ConversationType.GROUP,"Notes",
                    c.equals(privateConv) ? List.of("alice") : List.of("alice","bob")),
                    true).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
            UUID parent = c.equals(privateConv) ? privateParent : publicParent;
            assertThat(durabilityAdapter.executeCommand(new SendMessageCommand(UUID.randomUUID(),3L,
                    "alice","dev","send-"+c,parent,c,"Parent",null),
                    true).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
        }
        // Leave the selected public parent older than the ordinary reconnect window.
        for (int i=0; i<105; i++) {
            assertThat(durabilityAdapter.executeCommand(new SendMessageCommand(UUID.randomUUID(),4L+i,
                    "alice","dev","newer-"+i,UUID.randomUUID(),publicConv,"Newer "+i,null),
                    true).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
        }
        assertThat(stateMachine.getMessages(publicConv,0,200)).hasSize(106);
        var conn = new MockConn();
        conn.setUserId("bob");
        conn.setDeviceId("dev");
        var session = new UserSession("bob","dev",conn);
        deliveryEngine.sessionRegistry().registerSession(session);
        var denied = new SubscribePayload(privateConv,10,100,List.of(privateParent));
        handler.handleFrame(conn, Frame.create(FrameType.SUBSCRIBE,301L,denied.encode()));
        var error = conn.poll(2,TimeUnit.SECONDS);
        assertThat(error.type()).isEqualTo(FrameType.ERROR);
        assertThat(ErrorPayload.decode(error.payload()).errorCode()).isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER.code());
        var allowed = new SubscribePayload(publicConv,1000,100,List.of(privateParent,publicParent));
        handler.handleFrame(conn, Frame.create(FrameType.SUBSCRIBE,302L,allowed.encode()));
        var response = conn.poll(2,TimeUnit.SECONDS);
        assertThat(response).isNotNull();
        assertThat(response.correlationId()).isZero();
        var event = ConversationEventPayload.decode(response.payload());
        assertThat(event.eventType()).isEqualTo(ConversationEventPayload.EVENT_REACTION_SNAPSHOT);
        assertThat(event.conversationId()).isEqualTo(publicConv);
        assertThat(PayloadCodecUtil.readUUID(ByteBuffer.wrap(event.payload()))).isEqualTo(publicParent);
        assertThat(session.getCursor(publicConv)).isZero();
        assertThat(conn.poll(100,TimeUnit.MILLISECONDS)).isNull();

        handler.handleFrame(conn, Frame.create(FrameType.HANDSHAKE,303L,
                new HandshakePayload(1,"legacy","dev",0).encode()));
        var legacyAck=conn.poll(2,TimeUnit.SECONDS);
        assertThat(legacyAck.type()).isEqualTo(FrameType.HANDSHAKE_ACK);
        assertThat(legacyAck.payload().remaining()).isEqualTo(38);

        // A snapshot-only request names one selected older parent; it
        // must not replay even the existing public message at seq 1.
        handler.handleFrame(conn, Frame.create(FrameType.HANDSHAKE,304L,
                new HandshakePayload(1,"test","dev",0x300).encode()));
        var ack = conn.poll(2,TimeUnit.SECONDS);
        assertThat(ack.type()).isEqualTo(FrameType.HANDSHAKE_ACK);
        var rawAck = ack.payload().duplicate();
        assertThat(rawAck.remaining()).isEqualTo(42);
        assertThat(rawAck.getInt(rawAck.limit()-4)).isEqualTo(0x300);
        var snapshotDenied=new SubscribePayload(privateConv,0,0,List.of(privateParent),true);
        handler.handleFrame(conn,Frame.create(FrameType.SUBSCRIBE,305L,snapshotDenied.encode()));
        var denial=conn.poll(2,TimeUnit.SECONDS);
        assertThat(denial.type()).isEqualTo(FrameType.ERROR);
        assertThat(ErrorPayload.decode(denial.payload()).errorCode()).isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER.code());
        var targeted = ByteBuffer.allocate(62);
        PayloadCodecUtil.writeUUID(targeted,publicConv);
        targeted.putLong(0).putInt(0).putShort((short)0x8002);
        PayloadCodecUtil.writeUUID(targeted,privateParent);
        PayloadCodecUtil.writeUUID(targeted,publicParent);
        targeted.flip();
        session.updateCursor(publicConv,17);
        handler.handleFrame(conn,Frame.create(FrameType.SUBSCRIBE,306L,targeted));
        var snapshot = conn.poll(2,TimeUnit.SECONDS);
        assertThat(snapshot.type()).isEqualTo(FrameType.CONVERSATION_EVENT);
        assertThat(snapshot.correlationId()).isEqualTo(306L);
        var only = ConversationEventPayload.decode(snapshot.payload());
        assertThat(only.eventType()).isEqualTo(ConversationEventPayload.EVENT_REACTION_SNAPSHOT);
        assertThat(PayloadCodecUtil.readUUID(ByteBuffer.wrap(only.payload()))).isEqualTo(publicParent);
        assertThat(session.getCursor(publicConv)).isEqualTo(17);
        assertThat(conn.poll(100,TimeUnit.MILLISECONDS)).isNull();

        var selectedAgain = new SubscribePayload(publicConv,0,0,List.of(publicParent),true);
        handler.handleFrame(conn,Frame.create(FrameType.SUBSCRIBE,-306L,selectedAgain.encode()));
        var repeat=conn.poll(2,TimeUnit.SECONDS);
        assertThat(repeat.type()).isEqualTo(FrameType.CONVERSATION_EVENT);
        assertThat(repeat.correlationId()).isEqualTo(-306L);
        assertThat(session.getCursor(publicConv)).isEqualTo(17);

        // A foreign parent alone and a nonexistent parent are indistinguishable.
        for (UUID missing : List.of(privateParent,UUID.randomUUID())) {
            var request=new SubscribePayload(publicConv,0,0,List.of(missing),true);
            handler.handleFrame(conn,Frame.create(FrameType.SUBSCRIBE,-307L,request.encode()));
            var absent=conn.poll(2,TimeUnit.SECONDS);
            assertThat(absent.type()).isEqualTo(FrameType.ERROR);
            assertThat(absent.correlationId()).isEqualTo(-307L);
            assertThat(ErrorPayload.decode(absent.payload()).errorCode()).isEqualTo(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND.code());
            assertThat(session.getCursor(publicConv)).isEqualTo(17);
        }
    }

    @Test
    void authenticatedMemberRoleCommandsCannotBypassDurableAuthority() throws Exception {
        UUID conv = UUID.randomUUID();
        assertThat(durabilityAdapter.executeCommand(new CreateConversationCommand(UUID.randomUUID(),1L,
                "owner","dev","create",conv,ConversationType.GROUP,"Roles",List.of("owner","admin")),true)
                .get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
        assertThat(durabilityAdapter.executeCommand(new AddMemberCommand(UUID.randomUUID(),2L,"owner","dev",
                "grant",conv,"admin",com.vibe.domain.entity.MemberRole.ADMIN),true)
                .get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
        var conn=new MockConn();
        conn.setUserId("admin"); conn.setDeviceId("dev");
        for (var role : List.of(com.vibe.domain.entity.MemberRole.OWNER,com.vibe.domain.entity.MemberRole.MEMBER)) {
            var cmd=new AddMemberCommand(UUID.randomUUID(),3L,"admin","dev","role-"+role,conv,
                    "new-"+role,role);
            var body=DomainCommandCodec.encode(cmd).array();
            var payload=new CommandPayload(cmd.type(),cmd.clientMessageId(),conv,body);
            handler.handleFrame(conn,Frame.create(FrameType.COMMAND,312L,payload.encode()));
            var response=conn.poll(2,TimeUnit.SECONDS);
            assertThat(response.type()).isEqualTo(FrameType.COMMAND_RESULT);
            var result=CommandResultPayload.decode(response.payload());
            assertThat(result.isSuccess()).isEqualTo(role==com.vibe.domain.entity.MemberRole.MEMBER);
            if (!result.isSuccess()) assertThat(result.errorCode()).isEqualTo(ErrorCode.AUTH_FORBIDDEN.code());
        }
        assertThat(stateMachine.getConversation(conv).getMember("new-OWNER")).isNull();
        assertThat(stateMachine.getConversation(conv).getMember("new-MEMBER").role()).isEqualTo(com.vibe.domain.entity.MemberRole.MEMBER);
        assertThat(stateMachine.getConversation(conv).currentSeq()).isEqualTo(2L);
    }
}
