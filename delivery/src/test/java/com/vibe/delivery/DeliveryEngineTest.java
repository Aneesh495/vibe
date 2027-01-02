package com.vibe.delivery;

import com.vibe.domain.command.CreateConversationCommand;
import com.vibe.domain.command.AddReactionCommand;
import com.vibe.domain.command.RemoveReactionCommand;
import com.vibe.protocol.payload.PayloadCodecUtil;
import java.nio.ByteBuffer;
import com.vibe.domain.command.RegisterUserCommand;
import com.vibe.domain.command.SendMessageCommand;
import com.vibe.domain.entity.ConversationType;
import com.vibe.domain.event.MessageSentEvent;
import com.vibe.domain.state.CommandExecutionResult;
import com.vibe.domain.state.DomainStateMachine;
import com.vibe.protocol.ErrorCode;
import com.vibe.protocol.Frame;
import com.vibe.protocol.FrameType;
import com.vibe.protocol.payload.ConversationEventPayload;
import com.vibe.protocol.payload.ErrorPayload;
import com.vibe.transport.nio.TransportConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class DeliveryEngineTest {

    private static final AtomicLong CONN_ID_GEN = new AtomicLong(100);

    private DomainStateMachine stateMachine;
    private DeliveryEngine engine;

    @BeforeEach
    void setUp() {
        stateMachine = new DomainStateMachine();
        engine = new DeliveryEngine(stateMachine, 8);
    }

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
    }

    static class MockTransportConnection implements TransportConnection {
        private final long id = CONN_ID_GEN.incrementAndGet();
        private final BlockingQueue<Frame> receivedFrames = new LinkedBlockingQueue<>();
        private final AtomicBoolean open = new AtomicBoolean(true);
        private String userId;
        private String deviceId;
        private String username;

        @Override
        public long connectionId() {
            return id;
        }

        @Override
        public boolean send(Frame frame) {
            if (!open.get()) {
                return false;
            }
            return receivedFrames.offer(frame);
        }

        @Override
        public boolean isOpen() {
            return open.get();
        }

        @Override
        public boolean isClosed() {
            return !open.get();
        }

        @Override
        public void close() {
            open.set(false);
        }

        @Override
        public String userId() {
            return userId;
        }

        @Override
        public void setUserId(String userId) {
            this.userId = userId;
        }

        @Override
        public String deviceId() {
            return deviceId;
        }

        @Override
        public void setDeviceId(String deviceId) {
            this.deviceId = deviceId;
        }

        @Override
        public String username() {
            return username;
        }

        @Override
        public void setUsername(String username) {
            this.username = username;
        }

        public Frame pollFrame(long timeout, TimeUnit unit) throws InterruptedException {
            return receivedFrames.poll(timeout, unit);
        }

        public List<Frame> allFrames() {
            return new ArrayList<>(receivedFrames);
        }
    }

    @Test
    void testMonotonicFanoutToConversationMembers() throws Exception {
        // Register Alice and Bob
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "alice-id", "dev-1", "m1", "alice", "hash", "Alice", "", ""));
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "bob-id", "dev-2", "m2", "bob", "hash", "Bob", "", ""));

        // Create direct conversation
        UUID convId = UUID.randomUUID();
        stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "alice-id", "dev-1", "m3", convId, ConversationType.DIRECT, "Direct",
                List.of("alice-id", "bob-id")));

        // Connect Alice and Bob
        MockTransportConnection aliceConn = new MockTransportConnection();
        UserSession aliceSession = new UserSession("alice-id", "dev-1", aliceConn);
        engine.sessionRegistry().registerSession(aliceSession);

        MockTransportConnection bobConn = new MockTransportConnection();
        UserSession bobSession = new UserSession("bob-id", "dev-2", bobConn);
        engine.sessionRegistry().registerSession(bobSession);

        // Send two messages
        CommandExecutionResult res1 = stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "alice-id", "dev-1", "msg-1", UUID.randomUUID(), convId, "Hello Bob!", null));
        assertThat(res1.isSuccess()).isTrue();
        engine.dispatchDomainEvent(res1.event());

        CommandExecutionResult res2 = stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "bob-id", "dev-2", "msg-2", UUID.randomUUID(), convId, "Hey Alice!", null));
        assertThat(res2.isSuccess()).isTrue();
        engine.dispatchDomainEvent(res2.event());

        // Await delivery to Bob
        Frame bobFrame1 = bobConn.pollFrame(2, TimeUnit.SECONDS);
        assertThat(bobFrame1).isNotNull();
        assertThat(bobFrame1.type()).isEqualTo(FrameType.CONVERSATION_EVENT);
        ConversationEventPayload p1 = ConversationEventPayload.decode(bobFrame1.payload().duplicate());
        assertThat(p1.seqNumber()).isEqualTo(1L);
        assertThat(p1.senderUserId()).isEqualTo("alice-id");

        Frame bobFrame2 = bobConn.pollFrame(2, TimeUnit.SECONDS);
        assertThat(bobFrame2).isNotNull();
        assertThat(bobFrame2.type()).isEqualTo(FrameType.CONVERSATION_EVENT);
        ConversationEventPayload p2 = ConversationEventPayload.decode(bobFrame2.payload().duplicate());
        assertThat(p2.seqNumber()).isEqualTo(2L);
        assertThat(p2.senderUserId()).isEqualTo("bob-id");

        // A transport can expose a frame before the lane finishes fanout and records metrics.
        CountDownLatch fanoutCompleted = new CountDownLatch(1);
        engine.lanePool().getLane(convId).execute(fanoutCompleted::countDown);
        assertThat(fanoutCompleted.await(2, TimeUnit.SECONDS))
                .as("delivery lane finished both fanouts")
                .isTrue();

        assertThat(engine.metrics().totalDispatched()).isEqualTo(2L);
        assertThat(engine.metrics().totalDelivered()).isEqualTo(4L); // 2 frames x 2 users
    }

    @Test
    void testMultiDeviceSynchronization() throws Exception {
        // Register Alice and Bob
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "alice-id", "phone", "m1", "alice", "hash", "Alice", "", ""));
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "bob-id", "phone", "m2", "bob", "hash", "Bob", "", ""));

        UUID convId = UUID.randomUUID();
        stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "alice-id", "phone", "m3", convId, ConversationType.DIRECT, "Direct",
                List.of("alice-id", "bob-id")));

        // Alice connects from phone AND laptop
        MockTransportConnection alicePhone = new MockTransportConnection();
        UserSession alicePhoneSession = new UserSession("alice-id", "phone", alicePhone);
        engine.sessionRegistry().registerSession(alicePhoneSession);

        MockTransportConnection aliceLaptop = new MockTransportConnection();
        UserSession aliceLaptopSession = new UserSession("alice-id", "laptop", aliceLaptop);
        engine.sessionRegistry().registerSession(aliceLaptopSession);

        // Alice sends message from phone
        CommandExecutionResult res = stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "alice-id", "phone", "phone-msg-1", UUID.randomUUID(), convId, "Sent from phone", null));
        engine.dispatchDomainEvent(res.event());

        // Alice's laptop must receive the synchronized event!
        Frame laptopFrame = aliceLaptop.pollFrame(2, TimeUnit.SECONDS);
        assertThat(laptopFrame).isNotNull();
        ConversationEventPayload laptopPayload = ConversationEventPayload.decode(laptopFrame.payload().duplicate());
        assertThat(laptopPayload.seqNumber()).isEqualTo(1L);
        assertThat(laptopPayload.senderUserId()).isEqualTo("alice-id");
    }

    @Test
    void testSlowConsumerDisconnectionWithCursor() throws Exception {
        MockTransportConnection slowConn = new MockTransportConnection();
        UserSession slowSession = new UserSession("slow-user", "dev-slow", slowConn);

        // Fill queue to capacity
        Frame dummyFrame = Frame.empty(FrameType.CONVERSATION_EVENT, 0L);
        for (int i = 0; i < DeliveryConstants.MAX_PENDING_DELIVERIES_PER_SESSION; i++) {
            slowSession.tryEnqueue(dummyFrame, true, engine.metrics());
        }

        // Now queue is full. One more durable frame triggers slow consumer eviction!
        boolean admitted = slowSession.tryEnqueue(dummyFrame, true, engine.metrics());
        assertThat(admitted).isFalse();
        assertThat(slowConn.isOpen()).isFalse();
        assertThat(engine.metrics().slowConsumersDisconnected()).isGreaterThanOrEqualTo(1L);
    }

    @Test
    void reactionRemovalFansOutOnTheSameMonotonicConversationLane() throws Exception {
        UUID conv = UUID.randomUUID(), message = UUID.randomUUID();
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), 1L,
                "u1", "d1", "c1", "u1", "h", "U1", "", ""));
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), 1L,
                "u2", "d2", "c2", "u2", "h", "U2", "", ""));
        stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(), 1L,
                "u1", "d1", "create", conv, ConversationType.GROUP, "Reaction", List.of("u1","u2")));
        var peer = new MockTransportConnection();
        engine.sessionRegistry().registerSession(new UserSession("u2", "d2", peer));
        var sent = stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), 2L,
                "u1", "d1", "msg", message, conv, "message", null));
        engine.dispatchDomainEvent(sent.event());
        var added = stateMachine.apply(new com.vibe.domain.command.AddReactionCommand(UUID.randomUUID(), 3L,
                "u1", "d1", "react", message, conv, "👍"));
        engine.dispatchDomainEvent(added.event());
        var removed = stateMachine.apply(new com.vibe.domain.command.RemoveReactionCommand(UUID.randomUUID(), 4L,
                "u1", "d1", "unreact", message, conv, "👍"));
        assertThat(removed.event()).isNotNull();
        engine.dispatchDomainEvent(removed.event());
        for (int i = 1; i <= 3; i++) {
            Frame frame = peer.pollFrame(2, TimeUnit.SECONDS);
            assertThat(frame).isNotNull();
            var event = ConversationEventPayload.decode(frame.payload().duplicate());
            assertThat(event.seqNumber()).isEqualTo(i);
            if (i == 3) {
                assertThat(event.eventType()).isEqualTo(ConversationEventPayload.EVENT_REACTION_REMOVED);
                var body = java.nio.ByteBuffer.wrap(event.payload());
                assertThat(com.vibe.protocol.payload.PayloadCodecUtil.readUUID(body)).isEqualTo(message);
                assertThat(com.vibe.protocol.payload.PayloadCodecUtil.readString(body)).isEqualTo("👍");
                assertThat(body.hasRemaining()).isFalse();
            }
        }
    }

    @Test
    void testReplayConversationResumption() throws Exception {
        UUID convId = UUID.randomUUID();
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "u1", "d1", "c1", "u1", "h", "U1", "", ""));
        stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "u1", "d1", "c2", convId, ConversationType.GROUP, "Notes", List.of("u1")));

        UUID parent = UUID.randomUUID();
        for (int i = 1; i <= 5; i++) {
            stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), System.currentTimeMillis(),
                    "u1", "d1", "msg-" + i, i == 1 ? parent : UUID.randomUUID(),
                    convId, "Note " + i, null, i == 1 ? null : parent));
        }

        MockTransportConnection conn = new MockTransportConnection();
        UserSession session = new UserSession("u1", "d1", conn);

        // Replay from seq 3
        engine.replayConversation(convId, 3L, 10, session);

        // Should receive notes 3, 4, and 5
        Frame f3 = conn.pollFrame(1, TimeUnit.SECONDS);
        assertThat(f3).isNotNull();
        ConversationEventPayload p3 = ConversationEventPayload.decode(f3.payload().duplicate());
        assertThat(p3.seqNumber()).isEqualTo(3L);

        Frame f4 = conn.pollFrame(1, TimeUnit.SECONDS);
        assertThat(f4).isNotNull();
        ConversationEventPayload p4 = ConversationEventPayload.decode(f4.payload().duplicate());
        assertThat(p4.seqNumber()).isEqualTo(4L);

        Frame f5 = conn.pollFrame(1, TimeUnit.SECONDS);
        assertThat(f5).isNotNull();
        ConversationEventPayload p5 = ConversationEventPayload.decode(f5.payload().duplicate());
        assertThat(p5.seqNumber()).isEqualTo(5L);
        for (ConversationEventPayload payload : List.of(p3, p4, p5)) {
            var message = MessageSentEvent.decode(payload.eventId(), payload.conversationId(),
                    payload.seqNumber(), payload.senderUserId(), payload.timestamp(),
                    java.nio.ByteBuffer.wrap(payload.payload()));
            assertThat(message.replyToMessageId()).isEqualTo(parent);
        }
    }
    @Test
    void reconnectSendsAuthoritativeReactionStateForCachedParentWithoutAdvancingCursor() throws Exception {
        UUID convId = UUID.randomUUID();
        UUID parent = UUID.randomUUID();
        for (String user : List.of("alice","bob","carol")) {
            assertThat(stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), 1L,
                    user, "dev", "reg", user, "h", user, "", "")).isSuccess()).isTrue();
        }
        assertThat(stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(), 2L,
                "alice", "dev", "create", convId, ConversationType.GROUP, "Notes",
                List.of("alice","bob","carol"))).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), 3L,
                "alice", "dev", "send", parent, convId, "Parent", null)).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new AddReactionCommand(UUID.randomUUID(), 4L,
                "bob", "dev", "add", parent, convId, "yes")).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new RemoveReactionCommand(UUID.randomUUID(), 5L,
                "bob", "dev", "remove", parent, convId, "yes")).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new AddReactionCommand(UUID.randomUUID(), 6L,
                "carol", "dev", "add", parent, convId, "yes")).isSuccess()).isTrue();
        long watermark = stateMachine.getConversation(convId).currentSeq();
        MockTransportConnection conn = new MockTransportConnection();
        UserSession session = new UserSession("alice", "dev", conn);
        engine.replayConversation(convId, watermark + 1, 100, session,
                List.of(parent, UUID.randomUUID(), parent));
        Frame frame = conn.pollFrame(1, TimeUnit.SECONDS);
        assertThat(frame).isNotNull();
        var event = ConversationEventPayload.decode(frame.payload().duplicate());
        assertThat(event.eventType()).isEqualTo(ConversationEventPayload.EVENT_REACTION_SNAPSHOT);
        assertThat(event.seqNumber()).isEqualTo(watermark);
        assertThat(event.senderUserId()).isEmpty();
        var body = ByteBuffer.wrap(event.payload());
        assertThat(PayloadCodecUtil.readUUID(body)).isEqualTo(parent);
        assertThat(body.get()).isZero();
        assertThat(body.getShort()).isEqualTo((short) 1);
        assertThat(PayloadCodecUtil.readString(body)).isEqualTo("yes");
        assertThat(PayloadCodecUtil.readString(body)).isEqualTo("carol");
        assertThat(body.hasRemaining()).isFalse();
        assertThat(conn.pollFrame(100, TimeUnit.MILLISECONDS)).isNull();
        assertThat(session.getCursor(convId)).isZero();
        // An explicit empty set after a second removal is also authoritative.
        assertThat(stateMachine.apply(new RemoveReactionCommand(UUID.randomUUID(), 7L,
                "carol", "dev", "remove", parent, convId, "yes")).isSuccess()).isTrue();
        engine.replayConversation(convId, watermark + 1, 100, session, List.of(parent));
        var empty = ConversationEventPayload.decode(conn.pollFrame(1, TimeUnit.SECONDS).payload().duplicate());
        var emptyBody = ByteBuffer.wrap(empty.payload());
        assertThat(PayloadCodecUtil.readUUID(emptyBody)).isEqualTo(parent);
        assertThat(emptyBody.get()).isZero();
        assertThat(emptyBody.getShort()).isZero();
        assertThat(emptyBody.hasRemaining()).isFalse();
        assertThat(stateMachine.reactionSnapshots(convId, "outsider", List.of(parent))).isEmpty();
    }
    @Test
    void oversizedReactionSnapshotsAreExplicitlyUnavailableAndNeverPartial() throws Exception {
        UUID convId=UUID.randomUUID(), countParent=UUID.randomUUID(), byteParent=UUID.randomUUID();
        assertThat(stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(),1L,
                "alice","dev","reg","alice","h","Alice","","")).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(),2L,
                "alice","dev","create",convId,ConversationType.GROUP,"Notes",List.of("alice"))).isSuccess()).isTrue();
        for (UUID parent : List.of(countParent,byteParent)) {
            assertThat(stateMachine.apply(new SendMessageCommand(UUID.randomUUID(),3L,
                    "alice","dev","send-"+parent,parent,convId,"Parent",null)).isSuccess()).isTrue();
        }
        for (int n=0;n<256;n++) {
            assertThat(stateMachine.apply(new AddReactionCommand(UUID.randomUUID(),4L,
                    "alice","dev","add-"+n,countParent,convId,"e"+n)).isSuccess()).isTrue();
        }
        var bounded=stateMachine.reactionSnapshots(convId,"alice",List.of(countParent)).get(0);
        assertThat(bounded.complete()).isTrue();
        assertThat(bounded.actors()).hasSize(256);
        assertThat(stateMachine.apply(new AddReactionCommand(UUID.randomUUID(),5L,
                "alice","dev","over-count",countParent,convId,"extra")).isSuccess()).isTrue();
        // Valid wire strings can still exceed the complete-set byte budget.
        String longKey="x".repeat(65520);
        assertThat(stateMachine.apply(new AddReactionCommand(UUID.randomUUID(),6L,
                "alice","dev","over-bytes",byteParent,convId,longKey)).isSuccess()).isTrue();
        long watermark=stateMachine.getConversation(convId).currentSeq();
        var conn=new MockTransportConnection();
        var session=new UserSession("alice","dev",conn);
        engine.replayConversation(convId,watermark+1,100,session,List.of(countParent,byteParent));
        for (UUID parent : List.of(countParent,byteParent)) {
            Frame frame=conn.pollFrame(1,TimeUnit.SECONDS);
            assertThat(frame).isNotNull();
            var event=ConversationEventPayload.decode(frame.payload().duplicate());
            assertThat(event.eventType()).isEqualTo(ConversationEventPayload.EVENT_REACTION_SNAPSHOT);
            assertThat(event.seqNumber()).isEqualTo(watermark);
            var body=ByteBuffer.wrap(event.payload());
            assertThat(PayloadCodecUtil.readUUID(body)).isEqualTo(parent);
            assertThat(body.get()).isEqualTo((byte)1);
            assertThat(body.getShort()).isZero();
            assertThat(body.hasRemaining()).isFalse();
        }
        assertThat(session.getCursor(convId)).isZero();

        assertThat(stateMachine.apply(new RemoveReactionCommand(UUID.randomUUID(),7L,
                "alice","dev","remove-extra",countParent,convId,"extra")).isSuccess()).isTrue();
        var recovered=stateMachine.reactionSnapshots(convId,"alice",List.of(countParent)).get(0);
        assertThat(recovered.complete()).isTrue();
        assertThat(recovered.actors()).hasSize(256);
        assertThat(recovered.watermark()).isGreaterThan(watermark);
    }


    @Test
    void delayedMessageAndMutationFanoutCannotCrossHistoryEpoch() throws Exception {
        var f = restrictedReplayFixture();
        // The lane can run after new membership or block state has committed.
        // Use the actual committed parent identities and mutation commands.
        var peer = new MockTransportConnection();
        var session = new UserSession("bob", "dev", peer);
        engine.sessionRegistry().registerSession(session);
        for (var event : List.of(f.hiddenEvent(), f.visibleEvent(), f.blockedEvent())) {
            engine.dispatchDomainEvent(event);
        }
        var hiddenEdit = stateMachine.apply(new com.vibe.domain.command.EditMessageCommand(
                UUID.randomUUID(), 8L, "alice", "dev", "hidden-edit", f.hidden(), f.conv(), "changed"));
        assertThat(hiddenEdit.isSuccess()).isTrue();
        engine.dispatchDomainEvent(hiddenEdit.event());
        var hiddenReaction = stateMachine.apply(new AddReactionCommand(UUID.randomUUID(), 9L,
                "alice", "dev", "hidden-react", f.hidden(), f.conv(), "x"));
        assertThat(hiddenReaction.isSuccess()).isTrue();
        engine.dispatchDomainEvent(hiddenReaction.event());
        var hiddenRemoved = stateMachine.apply(new RemoveReactionCommand(UUID.randomUUID(), 10L,
                "alice", "dev", "hidden-unreact", f.hidden(), f.conv(), "x"));
        assertThat(hiddenRemoved.isSuccess()).isTrue();
        engine.dispatchDomainEvent(hiddenRemoved.event());
        var hiddenDelete = stateMachine.apply(new com.vibe.domain.command.DeleteMessageCommand(
                UUID.randomUUID(), 11L, "alice", "dev", "hidden-delete", f.hidden(), f.conv()));
        assertThat(hiddenDelete.isSuccess()).isTrue();
        engine.dispatchDomainEvent(hiddenDelete.event());
        var visibleEdit = stateMachine.apply(new com.vibe.domain.command.EditMessageCommand(
                UUID.randomUUID(), 12L, "alice", "dev", "visible-edit", f.visible(), f.conv(), "changed"));
        assertThat(visibleEdit.isSuccess()).isTrue();
        engine.dispatchDomainEvent(visibleEdit.event());
        var visibleReaction = stateMachine.apply(new AddReactionCommand(UUID.randomUUID(), 13L,
                "alice", "dev", "visible-react", f.visible(), f.conv(), "x"));
        assertThat(visibleReaction.isSuccess()).isTrue();
        engine.dispatchDomainEvent(visibleReaction.event());
        var visibleDelete = stateMachine.apply(new com.vibe.domain.command.DeleteMessageCommand(
                UUID.randomUUID(), 14L, "alice", "dev", "visible-delete", f.visible(), f.conv()));
        assertThat(visibleDelete.isSuccess()).isTrue();
        engine.dispatchDomainEvent(visibleDelete.event());
        CountDownLatch drained = new CountDownLatch(1);
        engine.lanePool().getLane(f.conv()).execute(drained::countDown);
        assertThat(drained.await(3, TimeUnit.SECONDS)).isTrue();

        var received = peer.allFrames().stream()
                .map(x -> ConversationEventPayload.decode(x.payload().duplicate())).toList();
        assertThat(received).extracting(ConversationEventPayload::seqNumber)
                .containsExactly(f.visibleSeq(), visibleEdit.assignedSeq(),
                        visibleReaction.assignedSeq(), visibleDelete.assignedSeq());
        assertThat(session.getCursor(f.conv())).isEqualTo(visibleDelete.assignedSeq());
    }

    @Test
    void refusedDurableReplayStopsBeforeNextSendAndKeepsAdmittedCursor() throws Exception {
        var f = restrictedReplayFixture();
        for (int i = 0; i < 2; i++) {
            assertThat(stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), 8L+i,
                    "alice", "dev", "later-"+i, UUID.randomUUID(), f.conv(), "later", null))
                    .isSuccess()).isTrue();
        }
        var peer = new MockTransportConnection() {
            private int attempts;
            @Override public boolean send(Frame frame) {
                if (frame.type() == FrameType.CONVERSATION_EVENT && ++attempts == 2) return false;
                return super.send(frame);
            }
        };
        var session = new UserSession("bob", "dev", peer);
        engine.replayConversation(f.conv(), 1L, 100, session);
        assertThat(peer.allFrames()).hasSize(1);
        assertThat(session.getCursor(f.conv())).isEqualTo(f.visibleSeq());
        assertThat(session.isConnected()).isFalse();
    }

    @Test
    void refusedLiveFrameTerminatesSessionWithoutAdvancingCursor() throws Exception {
        var f = restrictedReplayFixture();
        var peer = new MockTransportConnection() {
            @Override public boolean send(Frame frame) {
                return frame.type() != FrameType.CONVERSATION_EVENT && super.send(frame);
            }
        };
        var session = new UserSession("bob", "live", peer);
        engine.sessionRegistry().registerSession(session);
        var result = stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), 9L,
                "alice", "dev", "next", UUID.randomUUID(), f.conv(), "next", null));
        assertThat(result.isSuccess()).isTrue();
        engine.dispatchDomainEvent(result.event());
        CountDownLatch drained = new CountDownLatch(1);
        engine.lanePool().getLane(f.conv()).execute(drained::countDown);
        assertThat(drained.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(session.getCursor(f.conv())).isZero();
        assertThat(session.isConnected()).isFalse();
    }

    private record ReplayFixture(UUID conv, UUID hidden, UUID visible, UUID blocked, long visibleSeq,
                                 com.vibe.domain.event.DomainEvent hiddenEvent,
                                 com.vibe.domain.event.DomainEvent visibleEvent,
                                 com.vibe.domain.event.DomainEvent blockedEvent) {}

    private ReplayFixture restrictedReplayFixture() {
        UUID conv = UUID.randomUUID();
        UUID hidden = UUID.randomUUID(), visible = UUID.randomUUID(), blocked = UUID.randomUUID();
        for (String user : List.of("alice", "bob", "carol")) {
            assertThat(stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), 1L,
                    user, "dev", "register", user, "h", user, "", "")).isSuccess()).isTrue();
        }
        assertThat(stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(), 2L,
                "alice", "dev", "create", conv, ConversationType.GROUP, "Restricted",
                List.of("alice", "carol"))).isSuccess()).isTrue();
        stateMachine.getConversation(conv).setHistoryVisibility(
                com.vibe.domain.entity.HistoryVisibility.FROM_JOIN);
        var before = stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), 3L,
                "alice", "dev", "before", hidden, conv, "before join", null));
        assertThat(before.isSuccess()).isTrue();
        assertThat(stateMachine.apply(new com.vibe.domain.command.AddMemberCommand(UUID.randomUUID(), 4L,
                "alice", "dev", "join", conv, "bob",
                com.vibe.domain.entity.MemberRole.MEMBER)).isSuccess()).isTrue();
        var recent = stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), 5L,
                "alice", "dev", "after", visible, conv, "after join", null));
        assertThat(recent.isSuccess()).isTrue();
        var blockedSend = stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), 6L,
                "carol", "dev", "blocked", blocked, conv, "blocked sender", null));
        assertThat(blockedSend.isSuccess()).isTrue();
        assertThat(stateMachine.apply(new com.vibe.domain.command.BlockUserCommand(UUID.randomUUID(), 7L,
                "bob", "dev", "block", "carol")).isSuccess()).isTrue();

        return new ReplayFixture(conv, hidden, visible, blocked, recent.assignedSeq(),
                before.event(), recent.event(), blockedSend.event());
    }

    @Test
    void restrictedReplayPaginatesVisibleMessagesAndDoesNotAdvanceHiddenCursor() throws Exception {
        var f = restrictedReplayFixture();
        var peer = new MockTransportConnection();
        var session = new UserSession("bob", "dev", peer);
        engine.replayConversation(f.conv(), 1L, 1, session);
        Frame frame = peer.pollFrame(1, TimeUnit.SECONDS);
        assertThat(frame).isNotNull();
        var row = ConversationEventPayload.decode(frame.payload().duplicate());
        assertThat(row.seqNumber()).isEqualTo(f.visibleSeq());
        assertThat(session.getCursor(f.conv())).isEqualTo(f.visibleSeq());
        engine.replayConversation(f.conv(), f.visibleSeq() + 1, 100, session);
        assertThat(peer.pollFrame(100, TimeUnit.MILLISECONDS)).isNull();
        assertThat(session.getCursor(f.conv())).isEqualTo(f.visibleSeq());
    }

    @Test
    void selectedReactionParentsUseSameHistoryAndBlockedSenderRules() {
        var f = restrictedReplayFixture();
        var snapshots = stateMachine.reactionSnapshots(f.conv(), "bob",
                List.of(f.hidden(), f.blocked(), f.visible()));
        assertThat(snapshots).extracting(DomainStateMachine.ReactionSnapshot::messageId)
                .containsExactly(f.visible());
    }

    @Test
    void directDeliveryReplayRejectsNonmembersAndOldJoinEpoch() throws Exception {
        var f = restrictedReplayFixture();
        var outsider = new MockTransportConnection();
        var outsiderSession = new UserSession("unknown", "dev", outsider);
        engine.replayConversation(f.conv(), 1L, 100, outsiderSession);
        assertThat(outsider.pollFrame(100, TimeUnit.MILLISECONDS)).isNull();
        assertThat(outsiderSession.getCursor(f.conv())).isZero();

        assertThat(stateMachine.apply(new com.vibe.domain.command.RemoveMemberCommand(
                UUID.randomUUID(), 8L, "alice", "dev", "remove", f.conv(), "bob")).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new com.vibe.domain.command.AddMemberCommand(
                UUID.randomUUID(), 9L, "alice", "dev", "rejoin", f.conv(), "bob",
                com.vibe.domain.entity.MemberRole.MEMBER)).isSuccess()).isTrue();
        var peer = new MockTransportConnection();
        var session = new UserSession("bob", "dev", peer);
        engine.replayConversation(f.conv(), 1L, 100, session);
        assertThat(peer.pollFrame(100, TimeUnit.MILLISECONDS)).isNull();
        assertThat(session.getCursor(f.conv())).isZero();
        assertThat(stateMachine.reactionSnapshots(f.conv(), "bob", List.of(f.visible()))).isEmpty();
    }

    @Test
    void replayFindsSparseHighSequenceWithoutEnumeratingAbsentSequences() throws Exception {
        UUID conv = UUID.randomUUID();
        assertThat(stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), 1L,
                "alice", "dev", "reg", "alice", "h", "Alice", "", "")).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(), 2L,
                "alice", "dev", "create", conv, ConversationType.GROUP, "Sparse",
                List.of("alice"))).isSuccess()).isTrue();
        long boundary = 100_000_010L;
        stateMachine.getConversation(conv).setCurrentSeq(boundary);
        var sent = stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), 3L,
                "alice", "dev", "late-send", UUID.randomUUID(), conv, "Sparse send", null));
        assertThat(sent.isSuccess()).isTrue();
        assertThat(sent.assignedSeq()).isEqualTo(boundary + 1);
        var peer = new MockTransportConnection();
        var session = new UserSession("alice", "dev", peer);
        engine.replayConversation(conv, boundary, 100, session);
        Frame frame = peer.pollFrame(1, TimeUnit.SECONDS);
        assertThat(frame).isNotNull();
        assertThat(ConversationEventPayload.decode(frame.payload().duplicate()).seqNumber())
                .isEqualTo(boundary + 1);
        assertThat(session.getCursor(conv)).isEqualTo(boundary + 1);
        assertThat(stateMachine.getMessages(conv, boundary, 100)).hasSize(1);
    }
    @Test
    void replayPageRechecksVisibilityAndDoesNotAdvanceCursorOnPartialAdmission() throws Exception {
        var f = restrictedReplayFixture();
        var first = stateMachine.visibleReplayPage(f.conv(),"bob",0,0,1,false).orElseThrow();
        assertThat(first.messages()).extracting(row -> row.send().messageId()).containsExactly(f.visible());
        assertThat(first.nextAfterSeq()).isEqualTo(f.visibleSeq());
        // A blocked row after the visible row is not a continuation.
        assertThat(first.hasMore()).isFalse();
        assertThat(stateMachine.visibleReplayPage(f.conv(),"unknown",0,0,100,false)).isEmpty();
        for (int i=0;i<2;i++)
            assertThat(stateMachine.apply(new SendMessageCommand(UUID.randomUUID(),8L+i,"alice","dev",
                    "paged-later-"+i,UUID.randomUUID(),f.conv(),"later",null)).isSuccess()).isTrue();
        var multi=stateMachine.visibleReplayPage(f.conv(),"bob",0,0,100,false).orElseThrow();
        assertThat(multi.messages()).hasSize(3);
        var peer = new MockTransportConnection() {
            private int attempts;
            @Override public boolean send(Frame frame) {
                if (frame.type() == FrameType.CONVERSATION_EVENT && ++attempts == 2) return false;
                return super.send(frame);
            }
        };
        var session = new UserSession("bob","dev",peer);
        engine.enqueueReplayPage(multi,session,91L);
        assertThat(peer.allFrames()).hasSize(1);
        assertThat(peer.allFrames().get(0).correlationId()).isEqualTo(91L);
        assertThat(session.getCursor(f.conv())).isZero();
        assertThat(session.isConnected()).isFalse();
        // Reauthorization occurs on the next page after a membership change.
        assertThat(stateMachine.apply(new com.vibe.domain.command.RemoveMemberCommand(
                UUID.randomUUID(),11L,"alice","dev","remove-page",f.conv(),"bob")).isSuccess()).isTrue();
        assertThat(stateMachine.visibleReplayPage(f.conv(),"bob",first.nextAfterSeq(),
                first.watermark(),100,false)).isEmpty();
    }

}
