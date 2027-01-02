package com.vibe.delivery;

import com.vibe.domain.command.CreateConversationCommand;
import com.vibe.domain.command.RegisterUserCommand;
import com.vibe.domain.command.SendMessageCommand;
import com.vibe.domain.entity.ConversationType;
import com.vibe.domain.state.CommandExecutionResult;
import com.vibe.domain.state.DomainStateMachine;
import com.vibe.protocol.ErrorCode;
import com.vibe.protocol.Frame;
import com.vibe.protocol.FrameType;
import com.vibe.protocol.payload.ConversationEventPayload;
import com.vibe.protocol.payload.ErrorPayload;
import com.vibe.transport.nio.TransportConnection;
import com.vibe.transport.nio.NioServerTransport;
import com.vibe.transport.nio.NioClientTransport;
import com.vibe.transport.nio.NioConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Acceptance test for bounded concurrency, backpressure, slow consumer eviction,
 * transient signal shedding, and resumable cursor recovery.
 */
class BackpressureAndSlowConsumerAcceptanceTest {

    private DomainStateMachine stateMachine;
    private DeliveryEngine engine;

    @BeforeEach
    void setUp() {
        stateMachine = new DomainStateMachine();
        engine = new DeliveryEngine(stateMachine, 16);
    }

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
    }

    static class InstrumentedConnection implements TransportConnection {
        private static final AtomicLong ID_GEN = new AtomicLong(1000);
        private final long id = ID_GEN.incrementAndGet();
        private final BlockingQueue<Frame> queue;
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final AtomicInteger sendCallCount = new AtomicInteger(0);
        private volatile boolean artificiallySlow = false;
        private volatile long artificialDelayMs = 0;

        InstrumentedConnection(int capacity) {
            this.queue = new LinkedBlockingQueue<>(capacity);
        }

        void setArtificiallySlow(long delayMs) {
            this.artificiallySlow = true;
            this.artificialDelayMs = delayMs;
        }

        @Override
        public long connectionId() {
            return id;
        }

        @Override
        public boolean send(Frame frame) {
            if (!open.get()) {
                return false;
            }
            sendCallCount.incrementAndGet();
            if (artificiallySlow && artificialDelayMs > 0) {
                try {
                    Thread.sleep(artificialDelayMs);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            return queue.offer(frame);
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
        public String userId() { return "test-user"; }
        @Override
        public void setUserId(String userId) {}
        @Override
        public String deviceId() { return "test-dev"; }
        @Override
        public void setDeviceId(String deviceId) {}
        @Override
        public String username() { return "test"; }
        @Override
        public void setUsername(String username) {}

        Frame poll(long timeout, TimeUnit unit) throws InterruptedException {
            return queue.poll(timeout, unit);
        }

        int size() {
            return queue.size();
        }
    }

    @Test
    void testHealthyTcpSessionSurvivesMoreThanLifetimeQueueLimit() throws Exception {
        AtomicReference<UserSession> live = new AtomicReference<>();
        BlockingQueue<Frame> received = new LinkedBlockingQueue<>();
        NioServerTransport server = new NioServerTransport("127.0.0.1", 0, 1,
                (conn, request) -> {
                    UserSession session = live.updateAndGet(previous ->
                            previous == null ? new UserSession("healthy", "dev", conn) : previous);
                    session.tryEnqueue(Frame.create(FrameType.CONVERSATION_EVENT,
                            request.correlationId(), request.payload()), true, engine.metrics());
                }, null, null, ForkJoinPool.commonPool());
        NioClientTransport client = new NioClientTransport(null, ForkJoinPool.commonPool());
        try {
            server.start();
            client.start();
            NioConnection conn = client.connect("127.0.0.1", server.boundPort(),
                    (c, frame) -> received.offer(frame), null).get(5, TimeUnit.SECONDS);
            int total = DeliveryConstants.MAX_PENDING_DELIVERIES_PER_SESSION + 32;
            for (int i = 0; i < total; i++) {
                assertThat(conn.send(Frame.create(FrameType.COMMAND, i + 1L,
                        ByteBuffer.wrap(new byte[]{(byte)i})))).isTrue();
                Frame echoed = received.poll(3, TimeUnit.SECONDS);
                assertThat(echoed).as("delivery %s after previous frame drained", i + 1).isNotNull();
                assertThat(echoed.type()).as("delivery %s", i + 1).isEqualTo(FrameType.CONVERSATION_EVENT);
                assertThat(echoed.correlationId()).isEqualTo(i + 1L);
                assertThat(echoed.payload().get()).isEqualTo((byte)i);
            }
            assertThat(live.get().isConnected()).isTrue();
            assertThat(live.get().pendingFrames()).isLessThanOrEqualTo(1);
            assertThat(engine.metrics().slowConsumersDisconnected()).isZero();
        } finally {
            client.stop();
            server.stop();
        }
    }

    @Test
    void testByteLimitAndFailedAdmissionRelease() {
        InstrumentedConnection conn = new InstrumentedConnection(20);
        UserSession session = new UserSession("bytes", "device", conn);
        Frame large = Frame.create(FrameType.CONVERSATION_EVENT, 1L,
                ByteBuffer.allocate(512 * 1024));
        int admitted = DeliveryConstants.MAX_PENDING_BYTES_PER_SESSION / large.totalSize();
        for (int i = 0; i < admitted; i++) {
            assertThat(session.tryEnqueue(large, true, engine.metrics())).isTrue();
        }
        assertThat(session.pendingBytes()).isEqualTo((long)admitted * large.totalSize());
        assertThat(session.tryEnqueue(large, false, engine.metrics())).isFalse();
        assertThat(session.isConnected()).isTrue();
        InstrumentedConnection tiny = new InstrumentedConnection(1);
        UserSession other = new UserSession("rejected", "device", tiny);
        assertThat(other.tryEnqueue(large, true, engine.metrics())).isTrue();
        assertThat(other.tryEnqueue(large, true, engine.metrics())).isFalse();
        assertThat(other.pendingFrames()).isEqualTo(1);
        assertThat(other.pendingBytes()).isEqualTo(large.totalSize());
    }

    @Test
    void testConcurrentReservationsAndInlineCompletion() throws Exception {
        ConcurrentLinkedQueue<Runnable> completions = new ConcurrentLinkedQueue<>();
        InstrumentedConnection delayed = new InstrumentedConnection(5000) {
            @Override public boolean sendTracked(Frame frame, Runnable drained) {
                if (!send(frame)) return false;
                completions.add(drained);
                return true;
            }
        };
        UserSession session = new UserSession("parallel", "device", delayed);
        Frame frame = Frame.empty(FrameType.HEARTBEAT, 1L);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        AtomicInteger admitted = new AtomicInteger();
        try {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(pool.submit(() -> {
                    for (int n = 0; n < 400; n++) {
                        if (session.tryEnqueue(frame, false, engine.metrics())) {
                            admitted.incrementAndGet();
                        }
                    }
                }));
            }
            for (Future<?> result : results) result.get(5, TimeUnit.SECONDS);
            assertThat(admitted.get()).isEqualTo(DeliveryConstants.MAX_PENDING_DELIVERIES_PER_SESSION);
            assertThat(session.pendingFrames()).isEqualTo(admitted.get());
            assertThat(session.pendingBytes()).isEqualTo((long)admitted.get()*frame.totalSize());
            Runnable release;
            while ((release = completions.poll()) != null) release.run();
            assertThat(session.pendingFrames()).isZero();
            assertThat(session.pendingBytes()).isZero();
            assertThat(session.tryEnqueue(frame, true, engine.metrics())).isTrue();
            completions.remove().run();
            assertThat(session.pendingFrames()).isZero();
        } finally {
            pool.shutdownNow();
        }
        UserSession inline = new UserSession("inline", "device", new InstrumentedConnection(1) {
            @Override public boolean sendTracked(Frame frame, Runnable drained) {
                drained.run();
                return true;
            }
        });
        for (int i = 0; i < 3000; i++) {
            assertThat(inline.tryEnqueue(frame, true, engine.metrics())).isTrue();
        }
        assertThat(inline.pendingFrames()).isZero();
        assertThat(inline.pendingBytes()).isZero();
    }

    @Test
    void testTransientSignalSheddingUnderLoad() {
        InstrumentedConnection conn = new InstrumentedConnection(5000);
        UserSession session = new UserSession("user-fast", "dev-1", conn);
        engine.sessionRegistry().registerSession(session);

        // Fill up to max pending capacity with dummy frames
        Frame dummyDurable = Frame.empty(FrameType.CONVERSATION_EVENT, 0L);
        for (int i = 0; i < DeliveryConstants.MAX_PENDING_DELIVERIES_PER_SESSION; i++) {
            boolean admitted = session.tryEnqueue(dummyDurable, true, engine.metrics());
            assertThat(admitted).isTrue();
        }

        assertThat(session.pendingFrames()).isEqualTo(DeliveryConstants.MAX_PENDING_DELIVERIES_PER_SESSION);

        // Now attempt to enqueue non-durable transient signal (typing indicator / heartbeat / presence)
        Frame typingSignal = Frame.empty(FrameType.HEARTBEAT, 0L);
        boolean signalAdmitted = session.tryEnqueue(typingSignal, false, engine.metrics());

        // Must be dropped without disconnecting the client!
        assertThat(signalAdmitted).isFalse();
        assertThat(conn.isOpen()).isTrue();
        assertThat(engine.metrics().droppedSignals()).isGreaterThanOrEqualTo(1L);
    }

    @Test
    void testSlowConsumerEvictionAndCleanCursorResume() throws Exception {
        UUID convId = UUID.randomUUID();
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "author", "dev-author", "c1", "author", "h", "Author", "", ""));
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "slowpoke", "dev-slow", "c2", "slowpoke", "h", "Slowpoke", "", ""));
        stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(), System.currentTimeMillis(),
                "author", "dev-author", "c3", convId, ConversationType.DIRECT, "Channel",
                List.of("author", "slowpoke")));

        InstrumentedConnection slowConn = new InstrumentedConnection(10000);
        UserSession slowSession = new UserSession("slowpoke", "dev-slow", slowConn);
        engine.sessionRegistry().registerSession(slowSession);

        // Fill pending queue to capacity
        Frame dummyFrame = Frame.empty(FrameType.CONVERSATION_EVENT, 0L);
        for (int i = 0; i < DeliveryConstants.MAX_PENDING_DELIVERIES_PER_SESSION; i++) {
            slowSession.tryEnqueue(dummyFrame, true, engine.metrics());
        }

        // Author sends a message while slowpoke's queue is saturated
        CommandExecutionResult res = stateMachine.apply(new SendMessageCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                "author", "dev-author", "m1", UUID.randomUUID(), convId,
                "Important message during saturation", null
        ));
        assertThat(res.isSuccess()).isTrue();

        // Dispatch domain event - slow consumer must be terminated cleanly
        engine.dispatchDomainEvent(res.event());

        // Give worker thread a moment to process the lane
        Thread.sleep(150);

        // Verify slow consumer was disconnected
        assertThat(slowConn.isOpen()).isFalse();
        assertThat(engine.metrics().slowConsumersDisconnected()).isGreaterThanOrEqualTo(1L);

        // Slow consumer reconnects with a fresh socket connection and replays from cursor
        InstrumentedConnection freshConn = new InstrumentedConnection(1000);
        UserSession reconnectedSession = new UserSession("slowpoke", "dev-slow", freshConn);
        engine.sessionRegistry().registerSession(reconnectedSession);

        // Replay from cursor 0 (or last acknowledged)
        engine.replayConversation(convId, 1L, 50, reconnectedSession);

        Frame replayed = freshConn.poll(2, TimeUnit.SECONDS);
        assertThat(replayed).isNotNull();
        assertThat(replayed.type()).isEqualTo(FrameType.CONVERSATION_EVENT);
        ConversationEventPayload payload = ConversationEventPayload.decode(replayed.payload().duplicate());
        assertThat(payload.seqNumber()).isEqualTo(1L);
        com.vibe.domain.event.MessageSentEvent decoded = com.vibe.domain.event.MessageSentEvent.decode(
                payload.eventId(), payload.conversationId(), payload.seqNumber(),
                payload.senderUserId(), payload.timestamp(), java.nio.ByteBuffer.wrap(payload.payload())
        );
        assertThat(decoded.content()).isEqualTo("Important message during saturation");
    }
}
