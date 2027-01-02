package com.vibe.sdk;

import com.vibe.domain.entity.ConversationType;
import com.vibe.domain.event.MessageSentEvent;
import com.vibe.protocol.payload.AuthResultPayload;
import com.vibe.protocol.payload.CommandResultPayload;
import com.vibe.protocol.payload.ConversationEventPayload;
import com.vibe.sdk.client.VibeClient;
import com.vibe.sdk.client.VibeClientListener;
import com.vibe.sdk.config.VibeClientConfig;
import com.vibe.sdk.storage.StoredConversation;
import com.vibe.sdk.storage.StoredMessage;
import com.vibe.server.VibeServer;
import com.vibe.server.VibeServerConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.concurrent.ExecutionException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.vibe.domain.command.DomainCommandCodec;
import com.vibe.domain.command.SendMessageCommand;
import com.vibe.protocol.ErrorCode;
import com.vibe.protocol.FrameHeader;
import com.vibe.protocol.FrameType;
import com.vibe.protocol.ProtocolConstants;
import com.vibe.protocol.payload.CommandPayload;
import com.vibe.protocol.payload.CommandType;
import com.vibe.sdk.storage.MessageDeliveryStatus;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

class VibeClientIntegrationTest {

    private VibeServer server;
    private int tcpPort;
    private int wsPort;
    private Path serverDir;

    private static int findFreePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            s.setReuseAddress(true);
            return s.getLocalPort();
        }
    }

    @BeforeEach
    void setUp(@TempDir Path tempDir) throws Exception {
        this.serverDir = tempDir.resolve("server");
        this.tcpPort = findFreePort();
        this.wsPort = findFreePort();

        VibeServerConfig config = VibeServerConfig.builder()
                .mode(VibeServerConfig.ServerMode.STANDALONE)
                .tcpPort(tcpPort)
                .wsPort(wsPort)
                .tlsEnabled(false)
                .storageDir(serverDir)
                .deliveryLanes(4)
                .build();

        server = new VibeServer(config);
        server.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void testClientRegistrationLoginAndMessageExchange(@TempDir Path clientDir) throws Exception {
        VibeClientConfig clientConfig = VibeClientConfig.builder()
                .host("127.0.0.1")
                .port(tcpPort)
                .tlsEnabled(false)
                .deviceId("test-dev-1")
                .storageDir(clientDir)
                .build();

        try (VibeClient client = new VibeClient(clientConfig)) {
            BlockingQueue<ConversationEventPayload> receivedEvents = new LinkedBlockingQueue<>();
            client.addListener(new VibeClientListener() {
                @Override
                public void onMessageReceived(ConversationEventPayload event) {
                    receivedEvents.offer(event);
                }
            });

            client.start().get(5, TimeUnit.SECONDS);

            // Register and Login
            AuthResultPayload authRes = client.register(
                    "alice", "pass123", "Alice In Wonderland", "Curiouser", "avatar.png"
            ).get(5, TimeUnit.SECONDS);

            assertThat(authRes.isSuccess()).isTrue();
            assertThat(client.isAuthenticated()).isTrue();
            assertThat(client.authenticatedUserId()).isNotEmpty();

            // Create Conversation
            CommandResultPayload createRes = client.createConversation(
                    ConversationType.GROUP, "Alice Group", List.of(client.authenticatedUserId())
            ).get(5, TimeUnit.SECONDS);

            assertThat(createRes.isSuccess()).isTrue();
            List<StoredConversation> convs = client.storage().getAllConversations();
            assertThat(convs).isNotEmpty();
            UUID convId = convs.get(0).conversationId();

            // Send Message
            CommandResultPayload sendRes = client.sendMessage(
                    convId, "Hello world via Java SDK!", null
            ).get(5, TimeUnit.SECONDS);

            assertThat(sendRes.isSuccess()).isTrue();

            // Event received via real-time fanout
            ConversationEventPayload event = receivedEvents.poll(5, TimeUnit.SECONDS);
            assertThat(event).isNotNull();
            assertThat(event.conversationId()).isEqualTo(convId);
            com.vibe.domain.event.MessageSentEvent mse = com.vibe.domain.event.MessageSentEvent.decode(
                    event.eventId(), event.conversationId(), event.seqNumber(),
                    event.senderUserId(), event.timestamp(), java.nio.ByteBuffer.wrap(event.payload())
            );
            assertThat(mse.content()).isEqualTo("Hello world via Java SDK!");

            // Verify SQLite message storage
            List<StoredMessage> storedMessages = client.storage().getMessages(convId, 10, 0);
            assertThat(storedMessages).isNotEmpty();
            assertThat(storedMessages.get(0).content()).isEqualTo("Hello world via Java SDK!");
        }
    }

    @Test
    void testOutboxInsertFailureCannotPublishOrLeavePhantomPendingMessage(@TempDir Path clientDir) throws Exception {
        VibeClientConfig clientConfig = VibeClientConfig.builder()
                .host("127.0.0.1").port(tcpPort).tlsEnabled(false)
                .deviceId("test-dev-atomic").storageDir(clientDir).build();
        try (VibeClient client = new VibeClient(clientConfig)) {
            BlockingQueue<ConversationEventPayload> events = new LinkedBlockingQueue<>();
            client.addListener(new VibeClientListener() {
                @Override public void onMessageReceived(ConversationEventPayload event) {
                    events.offer(event);
                }
            });
            client.start().get(5, TimeUnit.SECONDS);
            AuthResultPayload auth = client.register("atomicuser", "fixture-pass", "Atomic", "Fixture", "avatar.png")
                    .get(5, TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(client.createConversation(ConversationType.GROUP, "Atomic group",
                    List.of(client.authenticatedUserId())).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            UUID convId = client.storage().getAllConversations().get(0).conversationId();
            String db = "jdbc:sqlite:" + client.storage().databasePath().toAbsolutePath();
            try (var conn = DriverManager.getConnection(db); var stmt = conn.createStatement()) {
                stmt.execute("CREATE TRIGGER reject_outbox BEFORE INSERT ON outbox "
                        + "BEGIN SELECT RAISE(ABORT, 'fixture outbox insert rejected'); END");
            }
            boolean failed = false;
            try {
                client.sendMessage(convId, "must not publish", null).get(5, TimeUnit.SECONDS);
            } catch (ExecutionException expected) {
                failed = true;
            }
            List<StoredMessage> afterFailure = client.storage().getMessages(convId, 10, 0);
            var pendingAfterFailure = client.storage().getPendingOutbox();
            try (var conn = DriverManager.getConnection(db); var stmt = conn.createStatement()) {
                stmt.execute("DROP TRIGGER reject_outbox");
            }
            // A real accepted message is a positive control and a barrier to
            // detect the earlier unwanted publication in the same connection.
            var accepted = client.sendMessage(convId, "accepted control", null).get(5, TimeUnit.SECONDS);
            assertThat(accepted.isSuccess()).isTrue();
            var first = events.poll(5, TimeUnit.SECONDS);
            assertThat(first).isNotNull();
            var decoded = MessageSentEvent.decode(first.eventId(), first.conversationId(),
                    first.seqNumber(), first.senderUserId(), first.timestamp(),
                    java.nio.ByteBuffer.wrap(first.payload()));
            final boolean persistenceFailed = failed;
            assertSoftly(soft -> {
                soft.assertThat(persistenceFailed).as("Rejected durable write must fail the send").isTrue();
                soft.assertThat(afterFailure).as("No tentative row after transaction abort").isEmpty();
                soft.assertThat(pendingAfterFailure).as("No partial outbox item").isEmpty();
                soft.assertThat(decoded.content()).as("Only accepted control reached the event stream").isEqualTo("accepted control");
            });
        }
    }

    @Test
    void testPreviouslyAuthenticatedUserCanQueueWhileTransportIsDown(@TempDir Path clientDir) throws Exception {
        VibeClientConfig cfg = VibeClientConfig.builder()
                .host("127.0.0.1").port(tcpPort).tlsEnabled(false)
                .deviceId("fixture-offline").storageDir(clientDir)
                .reconnectInitialDelayMs(60_000).reconnectMaxDelayMs(60_000).build();
        try (VibeClient client = new VibeClient(cfg)) {
            client.start().get(5, TimeUnit.SECONDS);
            var auth = client.register("offlinefixture", "fixture-pass", "Offline", "Fixture", "avatar.png")
                    .get(5, TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(client.createConversation(ConversationType.GROUP, "Offline fixture",
                    List.of(client.authenticatedUserId())).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            UUID conv = client.storage().getAllConversations().getFirst().conversationId();
            // An actual server transport closure, not a mocked connection flag.
            server.close();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (client.isConnected() && System.nanoTime() < end) {
                Thread.sleep(10);
            }
            assertThat(client.isConnected()).as("server shutdown must close the actual peer socket").isFalse();
            assertThat(client.isAuthenticated()).isFalse();
            var accepted = client.sendMessage(conv, "offline fixture", null).get(5, TimeUnit.SECONDS);
            assertThat(accepted.isSuccess()).isTrue();
            assertThat(accepted.assignedSeq()).isZero();
            assertThat(accepted.committedTimestamp()).isZero();
            assertThat(client.storage().getPendingOutbox()).hasSize(1);
            var message = client.storage().getMessages(conv, 10, 0).getFirst();
            assertThat(message.status()).isEqualTo(com.vibe.sdk.storage.MessageDeliveryStatus.PENDING_OUTBOX);
            assertThat(message.content()).isEqualTo("offline fixture");
            var command = (com.vibe.domain.command.SendMessageCommand)
                    com.vibe.domain.command.DomainCommandCodec.decode(java.nio.ByteBuffer.wrap(
                            client.storage().getPendingOutbox().getFirst().payload()));
            assertThat(command.messageId()).isEqualTo(message.messageId());
            assertThat(command.callerUserId()).isEqualTo(auth.userId());
            Path database = client.storage().databasePath();
            client.logout().get(5, TimeUnit.SECONDS);
            assertThat(client.authenticatedUserId()).isNull();
            org.assertj.core.api.Assertions.assertThatThrownBy(client::storage)
                    .isInstanceOf(IllegalStateException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    client.sendMessage(conv, "must not enqueue after logout", null).get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class);
            String name = database.getFileName().toString().replaceFirst("\\.db$", "");
            try (var reopened = new com.vibe.sdk.storage.SqliteClientStorage(database.getParent(), name)) {
                assertThat(reopened.getPendingOutbox()).hasSize(1);
                assertThat(reopened.getPendingOutbox().getFirst().clientMessageId()).isEqualTo(command.clientMessageId());
                assertThat(reopened.getMessages(conv, 10, 0)).extracting(StoredMessage::content)
                        .containsExactly("offline fixture");
            }
        }
    }

    @Test
    void testSharedDeviceDoesNotExposeAnotherAccountCache(@TempDir Path clientDir) throws Exception {
        VibeClientConfig cfg = VibeClientConfig.builder()
                .host("127.0.0.1").port(tcpPort).tlsEnabled(false)
                .deviceId("fixture-shared").storageDir(clientDir).build();
        UUID firstConversation;
        String aliceId;
        try (VibeClient alice = new VibeClient(cfg)) {
            alice.start().get(5, TimeUnit.SECONDS);
            var auth = alice.register("fixturealice", "fixture-pass", "Alice", "Fixture", "avatar.png")
                    .get(5, TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            aliceId = auth.userId();
            assertThat(alice.createConversation(ConversationType.GROUP, "Alice private fixture",
                    List.of(aliceId)).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            firstConversation = alice.storage().getAllConversations().getFirst().conversationId();
            assertThat(alice.sendMessage(firstConversation, "Alice fixture", null)
                    .get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        }
        try (VibeClient bob = new VibeClient(cfg)) {
            bob.start().get(5, TimeUnit.SECONDS);
            var auth = bob.register("fixturebob", "fixture-pass", "Bob", "Fixture", "avatar.png")
                    .get(5, TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(auth.userId()).isNotEqualTo(aliceId);
            assertThat(bob.storage().getConversation(firstConversation)).isEmpty();
            assertThat(bob.storage().getMessages(firstConversation, 10, 0)).isEmpty();
            assertThat(bob.storage().getAllConversations()).isEmpty();
            assertThat(bob.storage().getPendingOutbox()).isEmpty();
            assertThat(bob.createConversation(ConversationType.GROUP, "Bob fixture",
                    List.of(auth.userId())).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            assertThat(bob.storage().getAllConversations()).extracting(StoredConversation::title)
                    .containsExactly("Bob fixture");
        }
        try (VibeClient aliceAgain = new VibeClient(cfg)) {
            aliceAgain.start().get(5, TimeUnit.SECONDS);
            var auth = aliceAgain.login("fixturealice", "fixture-pass").get(5, TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(auth.userId()).isEqualTo(aliceId);
            assertThat(aliceAgain.storage().getAllConversations()).extracting(StoredConversation::title)
                    .containsExactly("Alice private fixture");
            assertThat(aliceAgain.storage().getMessages(firstConversation, 10, 0))
                    .extracting(StoredMessage::content).containsExactly("Alice fixture");
        }
    }

    @Test
    void testRejectedAuthenticationRevokesLocalSendAuthority(@TempDir Path clientDir) throws Exception {
        VibeClientConfig cfg = VibeClientConfig.builder().host("127.0.0.1").port(tcpPort)
                .tlsEnabled(false).deviceId("fixture-auth-reject").storageDir(clientDir).build();
        try (VibeClient client = new VibeClient(cfg)) {
            client.start().get(5, TimeUnit.SECONDS);
            var auth = client.register("fixtureauth", "fixture-pass", "Auth", "Fixture", "avatar.png")
                    .get(5, TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(client.login("fixtureauth", "incorrect-password").get(5, TimeUnit.SECONDS).isSuccess()).isFalse();
            assertThat(client.isAuthenticated()).isFalse();
            assertThat(client.authenticatedUserId()).isNull();
        }
    }

    // The proxy forwards the real server protocol. It drops only the selected
    // synthetic SEND_MESSAGE event/result and never manufactures a response.
    private static final class ReceiptProxy implements AutoCloseable {
        private final ServerSocket listener;
        private final AtomicInteger upstreamPort;
        private final AtomicBoolean stripHandshakeCapabilities=new AtomicBoolean();
        private final AtomicInteger selectedContentRequests=new AtomicInteger();
        private final CompletableFuture<Integer> observedServerGrant=new CompletableFuture<>();
        private final boolean dropResult;
        private final boolean timeoutResult;
        private final AtomicReference<Socket> timeoutSource = new AtomicReference<>();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean armed = new AtomicBoolean();
        private final AtomicBoolean holdResult = new AtomicBoolean();
        private final CompletableFuture<Void> releaseResult = new CompletableFuture<>();
        private final CompletableFuture<CommandPayload> sentDuringHold = new CompletableFuture<>();
        private final AtomicLong selectedCorrelation = new AtomicLong(-1L);
        private final AtomicLong replayCorrelation = new AtomicLong(-1L);
        private final AtomicReference<CommandPayload> original = new AtomicReference<>();
        private final CompletableFuture<CommandPayload> replayed = new CompletableFuture<>();
        private final CompletableFuture<CommandResultPayload> replayedReceipt = new CompletableFuture<>();
        private final CompletableFuture<CommandResultPayload> authoritative = new CompletableFuture<>();
        private final java.util.Set<Socket> peers = ConcurrentHashMap.newKeySet();
        private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "receipt-proxy-fixture");
            thread.setDaemon(true);
            return thread;
        });

        ReceiptProxy(int port, boolean dropResult) throws IOException {
            this(port, dropResult, false);
        }

        ReceiptProxy(int port, boolean dropResult, boolean timeoutResult) throws IOException {
            this.upstreamPort = new AtomicInteger(port);
            this.dropResult = dropResult;
            this.timeoutResult = timeoutResult;
            listener = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
            workers.submit(this::acceptLoop);
        }

        int port() { return listener.getLocalPort(); }
        void stripHandshakeCapabilities() { stripHandshakeCapabilities.set(true); }
        void arm() { armed.set(true); }
        void holdReceipt() { holdResult.set(true); arm(); }
        void releaseReceipt() { releaseResult.complete(null); }
        void pointTo(int port) { upstreamPort.set(port); }
        void disconnectPeers() { for (Socket peer : peers) closePeer(peer); }

        private void acceptLoop() {
            while (!closed.get()) {
                Socket downstream = null;
                try {
                    downstream = listener.accept();
                    Socket upstream = new Socket(InetAddress.getByName("127.0.0.1"), upstreamPort.get());
                    peers.add(downstream);
                    peers.add(upstream);
                    Socket client = downstream;
                    workers.submit(() -> relay(client, upstream, true));
                    workers.submit(() -> relay(upstream, client, false));
                } catch (IOException failure) {
                    if (downstream != null) closePeer(downstream);
                    if (!closed.get()) authoritative.completeExceptionally(failure);
                }
            }
        }

        private void relay(Socket source, Socket target, boolean toServer) {
            try {
                InputStream input = source.getInputStream();
                OutputStream output = target.getOutputStream();
                while (!closed.get()) {
                    byte[] headerBytes = input.readNBytes(ProtocolConstants.HEADER_SIZE);
                    if (headerBytes.length == 0) return;
                    if (headerBytes.length != ProtocolConstants.HEADER_SIZE) throw new IOException("Short fixture header");
                    FrameHeader header = FrameHeader.decode(ByteBuffer.wrap(headerBytes));
                    byte[] body = input.readNBytes(header.payloadLength());
                    if (body.length != header.payloadLength()) throw new IOException("Short fixture body");
                    if (toServer && header.type()==FrameType.HANDSHAKE && stripHandshakeCapabilities.get()) {
                        var hello=com.vibe.protocol.payload.HandshakePayload.decode(ByteBuffer.wrap(body));
                        var legacy=new com.vibe.protocol.payload.HandshakePayload(hello.clientVersion(),
                                hello.clientId(),hello.deviceId(),0).encode();
                        byte[] replacement=new byte[legacy.remaining()]; legacy.get(replacement);
                        var modified=FrameHeader.create(FrameType.HANDSHAKE,header.flags(),header.correlationId(),replacement.length);
                        var serialized=ByteBuffer.allocate(ProtocolConstants.HEADER_SIZE); modified.encode(serialized);
                        output.write(serialized.array()); output.write(replacement); output.flush();
                        continue;
                    }
                    if (!toServer && header.type()==FrameType.HANDSHAKE_ACK)
                        observedServerGrant.complete(com.vibe.protocol.payload.HandshakeAckPayload.decode(
                                ByteBuffer.wrap(body)).grantedCapabilities());
                    if (toServer && header.type()==FrameType.CONTENT_SNAPSHOT_REQUEST)
                        selectedContentRequests.incrementAndGet();
                    if (toServer && header.type() == FrameType.COMMAND) {
                        var command = CommandPayload.decode(ByteBuffer.wrap(body));
                        if (command.commandType() == CommandType.SEND_MESSAGE) {
                            if (armed.get() && original.compareAndSet(null, command)) {
                                selectedCorrelation.set(header.correlationId());
                            } else if (original.get() != null && holdResult.get() && !releaseResult.isDone()) {
                                sentDuringHold.complete(command);
                            } else if (original.get() != null && !armed.get()) {
                                if (replayCorrelation.compareAndSet(-1L, header.correlationId())) {
                                    replayed.complete(command);
                                }
                            }
                        }
                    }
                    if (!toServer && timeoutResult && timeoutSource.get() == source
                            && header.type() == FrameType.CONVERSATION_EVENT) continue;
                    if (!toServer && armed.get() && original.get() != null) {
                        if (header.type() == FrameType.CONVERSATION_EVENT) {
                            // Only one synthetic send is in flight in this fixture.
                            continue;
                        }
                        if (header.type() == FrameType.COMMAND_RESULT
                                && header.correlationId() == selectedCorrelation.get()) {
                            var result = CommandResultPayload.decode(ByteBuffer.wrap(body));
                            if (timeoutResult) {
                                // The provider already committed; inject an ambiguous
                                // result at the TCP boundary rather than a real server failure.
                                timeoutSource.set(source);
                                var failure = CommandResultPayload.failure(ErrorCode.DURABILITY_TIMEOUT.code(),
                                        "fixture commit outcome unknown".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                var encoded = failure.encode();
                                byte[] replacement = new byte[encoded.remaining()];
                                encoded.get(replacement);
                                var replacementHeader = FrameHeader.create(FrameType.COMMAND_RESULT,
                                        header.flags(), header.correlationId(), replacement.length);
                                var serialized = ByteBuffer.allocate(ProtocolConstants.HEADER_SIZE);
                                replacementHeader.encode(serialized);
                                armed.set(false);
                                output.write(serialized.array());
                                output.write(replacement);
                                output.flush();
                                authoritative.complete(result);
                                continue;
                            }
                            if (dropResult) {
                                armed.set(false);
                                closePeer(source);
                                closePeer(target);
                                authoritative.complete(result);
                                return;
                            }
                            // Hold only the server-to-client response. The independent
                            // request relay still observes any incorrectly overtaking send.
                            if (holdResult.get()) {
                                authoritative.complete(result);
                                try { releaseResult.get(5, TimeUnit.SECONDS); }
                                catch (Exception failure) { throw new IOException("Fixture receipt hold failed", failure); }
                                armed.set(false);
                            }
                            // Keep event suppression active until the receipt is forwarded.
                            output.write(headerBytes);
                            output.write(body);
                            output.flush();
                            authoritative.complete(result);
                            continue;
                        }
                    }
                    if (!toServer && !armed.get() && header.type() == FrameType.COMMAND_RESULT
                            && header.correlationId() == replayCorrelation.get()) {
                        replayedReceipt.complete(CommandResultPayload.decode(ByteBuffer.wrap(body)));
                    }
                    output.write(headerBytes);
                    output.write(body);
                    output.flush();
                }
            } catch (IOException expectedOnClosure) {
                // A dropped receipt deliberately shuts down both sockets.
            } catch (RuntimeException invalidFrame) {
                authoritative.completeExceptionally(invalidFrame);
                replayed.completeExceptionally(invalidFrame);
                replayedReceipt.completeExceptionally(invalidFrame);
            } finally {
                closePeer(source);
                closePeer(target);
            }
        }

        private void closePeer(Socket peer) {
            peers.remove(peer);
            try { peer.close(); } catch (IOException ignored) { }
        }

        @Override public void close() throws IOException {
            closed.set(true);
            releaseReceipt();
            listener.close();
            for (Socket peer : peers) closePeer(peer);
            workers.shutdownNow();
            try {
                if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
                    throw new IOException("Fixture proxy workers did not stop");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted closing fixture proxy", interrupted);
            }
        }
    }

    private VibeClientConfig proxyConfig(ReceiptProxy proxy, Path clientDir, String device) {
        return VibeClientConfig.builder().host("127.0.0.1").port(proxy.port()).tlsEnabled(false)
                .deviceId(device).storageDir(clientDir)
                .reconnectInitialDelayMs(60_000).reconnectMaxDelayMs(60_000).build();
    }


    @Test
    void testOnlineDeliveryCannotOvertakeUnsettledDurableHead(@TempDir Path clientDir) throws Exception {
        try (ReceiptProxy proxy = new ReceiptProxy(tcpPort, false);
             VibeClient client = new VibeClient(proxyConfig(proxy, clientDir, "ordered-online"))) {
            client.start().get(5, TimeUnit.SECONDS);
            var auth = client.register("orderedonline", "fixture-pass", "Ordered", "Online", "avatar.png")
                    .get(5, TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(client.createConversation(ConversationType.GROUP,"Ordered online",List.of(auth.userId()))
                    .get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
            UUID conv=client.storage().getAllConversations().getFirst().conversationId();
            proxy.holdReceipt();
            var first=client.submitMessage(conv,"first durable",null,null);
            assertThat(proxy.authoritative.get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
            var second=client.submitMessage(conv,"second durable",null,null);
            assertThat(client.storage().getPendingOutbox()).hasSize(2);
            try {
                assertThatThrownBy(() -> proxy.sentDuringHold.get(350,TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                assertThat(server.stateMachine().getMessages(conv,1,10)).hasSize(1);
            } finally { proxy.releaseReceipt(); }
            var a=first.result().get(5,TimeUnit.SECONDS);
            var b=second.result().get(5,TimeUnit.SECONDS);
            assertThat(a.isSuccess()).isTrue();
            assertThat(b.isSuccess()).isTrue();
            assertThat(b.assignedSeq()).isGreaterThan(a.assignedSeq());
            assertThat(proxy.replayed.get(5,TimeUnit.SECONDS).clientMessageId())
                    .isNotEqualTo(proxy.original.get().clientMessageId());
            assertThat(client.storage().getPendingOutbox()).isEmpty();
            assertThat(server.stateMachine().getMessages(conv,1,10)).hasSize(2);
        }
    }


    @Test
    void testSettlementListenerCanAwaitAnotherOnlineSend(@TempDir Path clientDir) throws Exception {
        var config = VibeClientConfig.builder().host("127.0.0.1").port(tcpPort)
                .tlsEnabled(false).deviceId("settlement-reentrant").storageDir(clientDir).build();
        try (VibeClient client = new VibeClient(config)) {
            client.start().get(5, TimeUnit.SECONDS);
            var auth = client.register("settlementlistener", "fixture-pass", "Settlement", "", "")
                    .get(5, TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(client.createConversation(ConversationType.GROUP, "Reentrant receipt",
                    List.of(auth.userId())).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            UUID conv = client.storage().getAllConversations().getFirst().conversationId();
            var callbackResult = new CompletableFuture<CommandResultPayload>();
            var secondNotification = new CompletableFuture<UUID>();
            var calls = new AtomicInteger();
            client.addListener(new VibeClientListener() {
                @Override public void onOutboxSettled(VibeClient source, String userId, UUID conversationId) {
                    if (calls.incrementAndGet() == 1) {
                        try {
                            callbackResult.complete(source.sendMessage(conversationId, "from listener", null)
                                    .get(2, TimeUnit.SECONDS));
                        } catch (Exception error) {
                            callbackResult.completeExceptionally(error);
                        }
                    } else {
                        secondNotification.complete(conversationId);
                    }
                }
            });
            var initial = client.sendMessage(conv, "initial receipt", null).get(5, TimeUnit.SECONDS);
            assertThat(initial.isSuccess()).isTrue();
            var nested = callbackResult.get(5, TimeUnit.SECONDS);
            assertThat(nested.isSuccess()).isTrue();
            assertThat(nested.assignedSeq()).isGreaterThan(initial.assignedSeq());
            assertThat(secondNotification.get(5, TimeUnit.SECONDS)).isEqualTo(conv);
            assertThat(calls.get()).isEqualTo(2);
            assertThat(client.storage().getPendingOutbox()).isEmpty();
            assertThat(server.stateMachine().getMessages(conv, 1, 10)).hasSize(2);
        }
    }

    @Test
    void testAmbiguousHeadBlocksNewOnlineSendUntilReconnect(@TempDir Path clientDir) throws Exception {
        try (ReceiptProxy proxy=new ReceiptProxy(tcpPort,false,true)) {
            var cfg=proxyConfig(proxy,clientDir,"ordered-ambiguous");
            UUID conv;
            String firstId,secondId;
            try (VibeClient client=new VibeClient(cfg)) {
                client.start().get(5,TimeUnit.SECONDS);
                var auth=client.register("orderedambiguous","fixture-pass","Ordered","Ambiguous","avatar.png")
                        .get(5,TimeUnit.SECONDS);
                assertThat(auth.isSuccess()).isTrue();
                assertThat(client.createConversation(ConversationType.GROUP,"Ordered ambiguous",List.of(auth.userId()))
                        .get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                conv=client.storage().getAllConversations().getFirst().conversationId();
                proxy.arm();
                var first=client.sendMessage(conv,"uncertain head",null).get(5,TimeUnit.SECONDS);
                assertThat(first.isOutcomeUncertain()).isTrue();
                var original=proxy.original.get();
                firstId=original.clientMessageId();
                var second=client.sendMessage(conv,"deferred tail",null).get(5,TimeUnit.SECONDS);
                assertThat(second.assignedSeq()).as("Blocked tail receives local acceptance only").isZero();
                var list=client.storage().getPendingOutbox();
                assertThat(list).hasSize(2);
                assertThat(list.getFirst().clientMessageId()).isEqualTo(firstId);
                secondId=list.getLast().clientMessageId();
                assertThatThrownBy(() -> proxy.replayed.get(350,TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                assertThat(server.stateMachine().getMessages(conv,1,10)).hasSize(1);
            }
            try (VibeClient reopened=new VibeClient(cfg)) {
                reopened.start().get(5,TimeUnit.SECONDS);
                assertThat(reopened.login("orderedambiguous","fixture-pass").get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                assertThat(proxy.replayed.get(5,TimeUnit.SECONDS).clientMessageId()).isEqualTo(firstId);
                assertThat(proxy.replayed.get().body()).isEqualTo(proxy.original.get().body());
                long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                while(!reopened.storage().getPendingOutbox().isEmpty()&&System.nanoTime()<end)Thread.sleep(10);
                assertThat(reopened.storage().getPendingOutbox()).isEmpty();
                assertThat(server.stateMachine().getMessages(conv,1,10)).hasSize(2);
                assertThat(firstId).isNotEqualTo(secondId);
            }
        }
    }

    @Test
    void testLostAuthoritativeReceiptReplaysExactCommandAfterBothRestart(@TempDir Path clientDir) throws Exception {
        try (ReceiptProxy proxy = new ReceiptProxy(tcpPort, true)) {
            VibeClientConfig cfg = proxyConfig(proxy, clientDir, "fixture-lost-receipt");
            UUID conv;
            String account;
            CommandPayload original;
            SendMessageCommand send;
            CommandResultPayload committed;
            try (VibeClient client = new VibeClient(cfg)) {
                client.start().get(5, TimeUnit.SECONDS);
                var auth = client.register("lostreceipt", "fixture-pass", "Receipt", "Fixture", "avatar.png")
                        .get(5, TimeUnit.SECONDS);
                assertThat(auth.isSuccess()).isTrue();
                account = auth.userId();
                assertThat(client.createConversation(ConversationType.GROUP, "Receipt fixture",
                        List.of(account)).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
                conv = client.storage().getAllConversations().getFirst().conversationId();
                proxy.arm();
                var interrupted = client.sendMessage(conv, "lost response fixture", null);
                committed = proxy.authoritative.get(5, TimeUnit.SECONDS);
                assertThat(committed.isSuccess()).isTrue();
                assertThat(committed.assignedSeq()).isPositive();
                assertThatThrownBy(() -> interrupted.get(5, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
                original = proxy.original.get();
                send = (SendMessageCommand) DomainCommandCodec.decode(ByteBuffer.wrap(original.body()));
                assertThat(client.storage().getPendingOutbox()).hasSize(1);
                var queued = client.storage().getPendingOutbox().getFirst();
                assertThat(queued.clientMessageId()).isEqualTo(original.clientMessageId());
                assertThat(queued.payload()).isEqualTo(original.body());
                assertThat(server.stateMachine().getMessages(conv, 1, 10))
                        .singleElement().satisfies(message -> {
                            assertThat(message.messageId()).isEqualTo(send.messageId());
                            assertThat(message.seq()).isEqualTo(committed.assignedSeq());
                        });
            }

            // A new server instance reconstructs state from its actual WAL.
            // The client uses the same proxy address and account-scoped database.
            server.close();
            tcpPort = findFreePort();
            wsPort = findFreePort();
            server = new VibeServer(VibeServerConfig.builder()
                    .mode(VibeServerConfig.ServerMode.STANDALONE).tcpPort(tcpPort).wsPort(wsPort)
                    .tlsEnabled(false).storageDir(serverDir).deliveryLanes(4).build());
            server.start();
            proxy.pointTo(tcpPort);
            assertThat(server.stateMachine().getMessages(conv, 1, 10))
                    .singleElement().satisfies(message -> assertThat(message.messageId()).isEqualTo(send.messageId()));

            try (VibeClient reopened = new VibeClient(cfg)) {
                BlockingQueue<ConversationEventPayload> replayEvents = new LinkedBlockingQueue<>();
                reopened.addListener(new VibeClientListener() {
                    @Override public void onMessageReceived(ConversationEventPayload event) {
                        if (event.eventType() == ConversationEventPayload.EVENT_MESSAGE_SENT) replayEvents.offer(event);
                    }
                });
                reopened.start().get(5, TimeUnit.SECONDS);
                var auth = reopened.login("lostreceipt", "fixture-pass").get(5, TimeUnit.SECONDS);
                assertThat(auth.isSuccess()).isTrue();
                assertThat(auth.userId()).isEqualTo(account);
                CommandPayload retry = proxy.replayed.get(10, TimeUnit.SECONDS);
                assertThat(retry.clientMessageId()).isEqualTo(original.clientMessageId());
                assertThat(retry.body()).isEqualTo(original.body());
                var replayResult = proxy.replayedReceipt.get(10, TimeUnit.SECONDS);
                assertThat(replayResult.isSuccess()).isTrue();
                assertThat(replayResult.assignedSeq()).isEqualTo(committed.assignedSeq());
                assertThat(replayResult.payload()).isEqualTo(committed.payload());
                var replayEvent = replayEvents.poll(10, TimeUnit.SECONDS);
                assertThat(replayEvent).isNotNull();
                var replayMessage = MessageSentEvent.decode(replayEvent.eventId(), replayEvent.conversationId(),
                        replayEvent.seqNumber(), replayEvent.senderUserId(), replayEvent.timestamp(), ByteBuffer.wrap(replayEvent.payload()));
                assertThat(replayEvent.seqNumber()).isEqualTo(committed.assignedSeq());
                assertThat(replayMessage.messageId()).isEqualTo(send.messageId());
                assertThat(replayMessage.clientMessageId()).isEqualTo(original.clientMessageId());
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while ((!reopened.storage().getPendingOutbox().isEmpty()
                        || reopened.storage().getMessages(conv, 10, 0).getFirst().seqNumber() == 0)
                        && System.nanoTime() < end) Thread.sleep(10);
                assertThat(reopened.storage().getPendingOutbox()).isEmpty();
                assertThat(reopened.storage().getMessages(conv, 10, 0)).singleElement().satisfies(message -> {
                    assertThat(message.messageId()).isEqualTo(send.messageId());
                    assertThat(message.seqNumber()).isEqualTo(committed.assignedSeq());
                    assertThat(message.status()).isIn(MessageDeliveryStatus.COMMITTED, MessageDeliveryStatus.DELIVERED);
                });
                assertThat(server.stateMachine().getMessages(conv, 1, 10))
                        .singleElement().satisfies(message -> {
                            assertThat(message.messageId()).isEqualTo(send.messageId());
                            assertThat(message.clientMessageId()).isEqualTo(original.clientMessageId());
                            assertThat(message.seq()).isEqualTo(committed.assignedSeq());
                        });
                // A subsequent distinct command is a real server-side positive control.
                var next = reopened.sendMessage(conv, "next distinct fixture", null).get(5, TimeUnit.SECONDS);
                assertThat(next.isSuccess()).isTrue();
                // Receipt acknowledgments also occupy the conversation sequence space,
                // so message sequences need not be adjacent.
                assertThat(next.assignedSeq()).isGreaterThan(committed.assignedSeq());
                var history = server.stateMachine().getMessages(conv, 1, 10);
                assertThat(history).hasSize(2);
                assertThat(history.get(0).messageId()).isEqualTo(send.messageId());
                assertThat(history.get(0).seq()).isEqualTo(committed.assignedSeq());
                assertThat(history.get(1).seq()).isEqualTo(next.assignedSeq());
                assertThat(history.get(1).content()).isEqualTo("next distinct fixture");
            }
        }
    }

    @Test
    void testAuthoritativeReceiptRecordsSequenceWithoutFanoutEvent(@TempDir Path clientDir) throws Exception {
        try (ReceiptProxy proxy = new ReceiptProxy(tcpPort, false);
             VibeClient client = new VibeClient(proxyConfig(proxy, clientDir, "fixture-receipt-only"))) {
            client.start().get(5, TimeUnit.SECONDS);
            var auth = client.register("receiptonly", "fixture-pass", "Receipt", "Fixture", "avatar.png")
                    .get(5, TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(client.createConversation(ConversationType.GROUP, "Receipt only",
                    List.of(auth.userId())).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            UUID conv = client.storage().getAllConversations().getFirst().conversationId();
            proxy.arm();
            var result = client.sendMessage(conv, "receipt without event", null).get(5, TimeUnit.SECONDS);
            assertThat(result.isSuccess()).isTrue();
            assertThat(proxy.authoritative.get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(result.assignedSeq());
            assertThat(client.storage().getPendingOutbox()).isEmpty();
            var stored = client.storage().getMessages(conv, 10, 0).getFirst();
            assertThat(stored.status()).isEqualTo(MessageDeliveryStatus.COMMITTED);
            assertThat(stored.seqNumber()).as("Authoritative result must persist assigned sequence")
                    .isEqualTo(result.assignedSeq());
            assertThat(client.storage().getConversation(conv).orElseThrow().lastSeq())
                    .as("Receipt is not a contiguous replay frontier").isZero();
        }
    }

    @Test
    void testAmbiguousDurabilityReplyAfterActualCommitRetainsAndReplaysCommand(@TempDir Path clientDir) throws Exception {
        try (ReceiptProxy proxy = new ReceiptProxy(tcpPort, false, true)) {
            var cfg = proxyConfig(proxy, clientDir, "fixture-ambiguous-result");
            UUID conversation;
            SendMessageCommand sent;
            CommandPayload original;
            CommandResultPayload authoritative;
            try (VibeClient client = new VibeClient(cfg)) {
                client.start().get(5, TimeUnit.SECONDS);
                var auth = client.register("ambiguity", "fixture-pass", "Ambiguous", "Result", "avatar.png")
                        .get(5, TimeUnit.SECONDS);
                assertThat(auth.isSuccess()).isTrue();
                assertThat(client.createConversation(ConversationType.GROUP, "Ambiguous result",
                        List.of(auth.userId())).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
                conversation = client.storage().getAllConversations().getFirst().conversationId();
                proxy.arm();
                var result = client.sendMessage(conversation, "one committed message", null).get(5, TimeUnit.SECONDS);
                assertThat(result.errorCode()).isEqualTo(ErrorCode.DURABILITY_TIMEOUT.code());
                authoritative = proxy.authoritative.get(5, TimeUnit.SECONDS);
                assertThat(authoritative.isSuccess()).isTrue();
                original = proxy.original.get();
                sent = (SendMessageCommand) DomainCommandCodec.decode(ByteBuffer.wrap(original.body()));
                assertThat(client.storage().getPendingOutbox()).singleElement().satisfies(item -> {
                    assertThat(item.clientMessageId()).isEqualTo(original.clientMessageId());
                    assertThat(item.payload()).isEqualTo(original.body());
                });
                assertThat(client.storage().getMessages(conversation, 10, 0)).singleElement()
                        .satisfies(row -> assertThat(row.status()).isEqualTo(MessageDeliveryStatus.PENDING_OUTBOX));
                assertThat(server.stateMachine().getMessages(conversation, 1, 10)).hasSize(1);
            }
            try (VibeClient reopened = new VibeClient(cfg)) {
                reopened.start().get(5, TimeUnit.SECONDS);
                assertThat(reopened.login("ambiguity", "fixture-pass").get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
                var replay = proxy.replayed.get(10, TimeUnit.SECONDS);
                assertThat(replay.clientMessageId()).isEqualTo(original.clientMessageId());
                assertThat(replay.body()).isEqualTo(original.body());
                var receipt = proxy.replayedReceipt.get(10, TimeUnit.SECONDS);
                assertThat(receipt.assignedSeq()).isEqualTo(authoritative.assignedSeq());
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!reopened.storage().getPendingOutbox().isEmpty() && System.nanoTime() < end)
                    Thread.sleep(10);
                assertThat(reopened.storage().getPendingOutbox()).isEmpty();
                assertThat(reopened.storage().getMessages(conversation, 10, 0)).singleElement().satisfies(row -> {
                    assertThat(row.messageId()).isEqualTo(sent.messageId());
                    assertThat(row.seqNumber()).isEqualTo(authoritative.assignedSeq());
                    assertThat(row.status()).isIn(MessageDeliveryStatus.COMMITTED, MessageDeliveryStatus.DELIVERED);
                });
                assertThat(server.stateMachine().getMessages(conversation, 1, 10)).singleElement()
                        .satisfies(row -> assertThat(row.messageId()).isEqualTo(sent.messageId()));
            }
        }
    }

    @Test
    void testBackgroundDrainPausesOnAmbiguousReceiptUntilReauthentication(@TempDir Path clientDir) throws Exception {
        try (ReceiptProxy proxy = new ReceiptProxy(tcpPort, false, true)) {
            var cfg = proxyConfig(proxy, clientDir, "fixture-ambiguous-drain");
            UUID conversation;
            byte[] originalBytes;
            String commandId;
            try (VibeClient client = new VibeClient(cfg)) {
                client.start().get(5, TimeUnit.SECONDS);
                var auth = client.register("ambiguousdrain", "fixture-pass", "Drain", "Fixture", "avatar.png")
                        .get(5, TimeUnit.SECONDS);
                assertThat(auth.isSuccess()).isTrue();
                assertThat(client.createConversation(ConversationType.GROUP, "Drain fixture",
                        List.of(auth.userId())).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
                conversation = client.storage().getAllConversations().getFirst().conversationId();
                proxy.disconnectPeers();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (client.isConnected() && System.nanoTime() < end) Thread.sleep(10);
                assertThat(client.isConnected()).isFalse();
                assertThat(client.sendMessage(conversation, "offline drain", null).get(5, TimeUnit.SECONDS).assignedSeq())
                        .isZero();
                var item = client.storage().getPendingOutbox().getFirst();
                originalBytes = item.payload();
                commandId = item.clientMessageId();
            }
            proxy.arm();
            CommandResultPayload authoritative;
            try (VibeClient draining = new VibeClient(cfg)) {
                draining.start().get(5, TimeUnit.SECONDS);
                assertThat(draining.login("ambiguousdrain", "fixture-pass").get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
                authoritative = proxy.authoritative.get(10, TimeUnit.SECONDS);
                assertThat(authoritative.isSuccess()).isTrue();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (draining.storage().getPendingOutbox().stream().anyMatch(item -> item.retryCount() == 0)
                        && System.nanoTime() < end) Thread.sleep(10);
                assertThat(draining.storage().getPendingOutbox()).singleElement().satisfies(item -> {
                    assertThat(item.retryCount()).isEqualTo(1);
                    assertThat(item.clientMessageId()).isEqualTo(commandId);
                    assertThat(item.payload()).isEqualTo(originalBytes);
                });
                assertThatThrownBy(() -> proxy.replayed.get(250, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                assertThat(server.stateMachine().getMessages(conversation, 1, 10)).hasSize(1);
            }
            try (VibeClient reopened = new VibeClient(cfg)) {
                reopened.start().get(5, TimeUnit.SECONDS);
                assertThat(reopened.login("ambiguousdrain", "fixture-pass").get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
                var replay = proxy.replayed.get(10, TimeUnit.SECONDS);
                assertThat(replay.clientMessageId()).isEqualTo(commandId);
                assertThat(replay.body()).isEqualTo(originalBytes);
                assertThat(proxy.replayedReceipt.get(10, TimeUnit.SECONDS).assignedSeq())
                        .isEqualTo(authoritative.assignedSeq());
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!reopened.storage().getPendingOutbox().isEmpty() && System.nanoTime() < end)
                    Thread.sleep(10);
                assertThat(reopened.storage().getPendingOutbox()).isEmpty();
                assertThat(server.stateMachine().getMessages(conversation, 1, 10)).hasSize(1);
            }
        }
    }

    @Test
    void testSameSessionReconnectWhilePreviousDrainUnwindsRetainsWake(@TempDir Path clientDir) throws Exception {
        try (ReceiptProxy proxy = new ReceiptProxy(tcpPort, false, true)) {
            var cfg = proxyConfig(proxy, clientDir, "fixture-drain-reconnect-wake");
            var beforeRelease = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            var initialDrain = new java.util.concurrent.CountDownLatch(1);
            var armGate = new AtomicBoolean(false);
            var gateProblem = new AtomicReference<Throwable>();
            Runnable gate = () -> {
                if (!armGate.compareAndSet(true, false)) {
                    initialDrain.countDown();
                    return;
                }
                beforeRelease.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS))
                        gateProblem.set(new IllegalStateException("Fixture drain release timed out"));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    gateProblem.set(interrupted);
                }
            };
            try (VibeClient client = com.vibe.sdk.client.ControlledOutboxClient.create(cfg, gate)) {
                try {
                    client.start().get(5, TimeUnit.SECONDS);
                    var auth = client.register("samesessionwake", "fixture-pass", "Wake", "Fixture", "avatar.png")
                            .get(5, TimeUnit.SECONDS);
                    assertThat(auth.isSuccess()).isTrue();
                    assertThat(initialDrain.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(client.createConversation(ConversationType.GROUP, "Wake fixture",
                            List.of(auth.userId())).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
                    UUID conversation = client.storage().getAllConversations().getFirst().conversationId();
                    var originalStore = client.storage();

                    proxy.disconnectPeers();
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (client.isConnected() && System.nanoTime() < end) Thread.sleep(10);
                    assertThat(client.isConnected()).isFalse();
                    assertThat(client.sendMessage(conversation, "same-session replay", null).get(5, TimeUnit.SECONDS)
                            .assignedSeq()).isZero();
                    var queued = originalStore.getPendingOutbox().getFirst();
                    armGate.set(true);
                    proxy.arm();
                    client.connect().get(5, TimeUnit.SECONDS);
                    var authoritative = proxy.authoritative.get(10, TimeUnit.SECONDS);
                    assertThat(authoritative.isSuccess()).isTrue();
                    assertThat(beforeRelease.await(10, TimeUnit.SECONDS)).isTrue();
                    assertThat(originalStore.getPendingOutbox()).singleElement().satisfies(item -> {
                        assertThat(item.clientMessageId()).isEqualTo(queued.clientMessageId());
                        assertThat(item.retryCount()).isEqualTo(1);
                    });
                    // The old drain has already decided to stop, but has not
                    // released its worker flag. Reconnect the same local session.
                    proxy.disconnectPeers();
                    end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (client.isConnected() && System.nanoTime() < end) Thread.sleep(10);
                    assertThat(client.isConnected()).isFalse();
                    client.connect().get(5, TimeUnit.SECONDS);
                    end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!client.isAuthenticated() && System.nanoTime() < end) Thread.sleep(10);
                    // Resume publishes authentication and calls triggerDrain
                    // under this monitor. Acquiring it proves the wake was sent.
                    synchronized (client) {
                        assertThat(client.isAuthenticated()).isTrue();
                        assertThat(client.authenticatedUserId()).isEqualTo(auth.userId());
                        assertThat(client.storage()).isSameAs(originalStore);
                    }
                    release.countDown();

                    var replay = proxy.replayed.get(5, TimeUnit.SECONDS);
                    assertThat(replay.clientMessageId()).isEqualTo(queued.clientMessageId());
                    assertThat(replay.body()).isEqualTo(queued.payload());
                    assertThat(proxy.replayedReceipt.get(5, TimeUnit.SECONDS).assignedSeq())
                            .isEqualTo(authoritative.assignedSeq());
                    end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!originalStore.getPendingOutbox().isEmpty() && System.nanoTime() < end) Thread.sleep(10);
                    assertThat(originalStore.getPendingOutbox()).isEmpty();
                    assertThat(originalStore.getMessages(conversation,10,0)).singleElement().satisfies(row ->
                            assertThat(row.seqNumber()).isEqualTo(authoritative.assignedSeq()));
                    assertThat(server.stateMachine().getMessages(conversation,1,10)).hasSize(1);
                    assertThat(gateProblem.get()).isNull();
                } finally {
                    release.countDown();
                }
            }
        }
    }

    @Test
    void incomingMessageStorageFailureNeverAcknowledgesOrSkipsReplay(@TempDir Path clientDir) throws Exception {
        var cfg = VibeClientConfig.builder().host("127.0.0.1").port(tcpPort).tlsEnabled(false)
                .deviceId("fixture-incoming-atomic").storageDir(clientDir)
                .reconnectInitialDelayMs(60_000).reconnectMaxDelayMs(60_000).build();
        try (var client = new VibeClient(cfg)) {
            var events = new LinkedBlockingQueue<ConversationEventPayload>();
            client.addListener(new VibeClientListener() {
                @Override public void onMessageReceived(ConversationEventPayload event) {
                    if (event.eventType() == ConversationEventPayload.EVENT_MESSAGE_SENT) events.offer(event);
                }
            });
            client.start().get(5, TimeUnit.SECONDS);
            var auth = client.register("incomingatomic","fixture-pass","Incoming","Fixture","")
                    .get(5,TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(client.createConversation(ConversationType.GROUP,"Incoming atomic",List.of(auth.userId()))
                    .get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
            var conversation=client.storage().getAllConversations().getFirst().conversationId();
            var store=client.storage();
            String db="jdbc:sqlite:"+store.databasePath().toAbsolutePath();
            try (var conn=DriverManager.getConnection(db); var stmt=conn.createStatement()) {
                stmt.execute("CREATE TRIGGER reject_incoming_cursor BEFORE UPDATE OF last_seq ON conversations "
                        +"BEGIN SELECT RAISE(ABORT, 'fixture cursor failure'); END");
            }
            try {
                client.sendMessage(conversation,"committed while local cursor fails",null).get(5,TimeUnit.SECONDS);
            } catch (ExecutionException expected) {
                // A transport closure may race the authoritative command receipt.
            }
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(client.isConnected() && events.isEmpty() && System.nanoTime()<deadline) Thread.sleep(10);
            assertThat(server.stateMachine().getMessages(conversation,1,10)).hasSize(1);
            var remote=server.stateMachine().getMessages(conversation,1,10).getFirst();
            long cachedCursor=store.getConversation(conversation).orElseThrow().lastSeq();
            var cachedRows=store.getMessages(conversation,10,0);
            assertSoftly(soft -> {
                soft.assertThat(client.isConnected()).as("failed durable receive closes only this session").isFalse();
                soft.assertThat(events).as("no successful listener event without cursor commit").isEmpty();
                soft.assertThat(cachedCursor).isZero();
                soft.assertThat(cachedRows).noneMatch(
                        row -> row.status()==MessageDeliveryStatus.DELIVERED);
                soft.assertThat(server.stateMachine().getConversation(conversation).getMember(auth.userId()).lastDeliveredSeq())
                        .as("no delivery acknowledgement of failed local commit").isZero();
            });
            try (var conn=DriverManager.getConnection(db); var stmt=conn.createStatement()) {
                stmt.execute("DROP TRIGGER reject_incoming_cursor");
            }
            client.connect().get(5,TimeUnit.SECONDS);
            var replay=events.poll(10,TimeUnit.SECONDS);
            assertThat(replay).isNotNull();
            var decoded=MessageSentEvent.decode(replay.eventId(),replay.conversationId(),replay.seqNumber(),
                    replay.senderUserId(),replay.timestamp(),ByteBuffer.wrap(replay.payload()));
            assertThat(decoded.messageId()).isEqualTo(remote.messageId());
            assertThat(store.getConversation(conversation).orElseThrow().lastSeq()).isEqualTo(remote.seq());
            assertThat(store.getMessages(conversation,10,0)).singleElement().satisfies(row -> {
                assertThat(row.messageId()).isEqualTo(remote.messageId());
                assertThat(row.status()).isEqualTo(MessageDeliveryStatus.DELIVERED);
            });
        }
    }

    @Test
    void liveMessageMutationSurvivesLocalReopenAndKeepsOriginalSendSequence(@TempDir Path clientDir) throws Exception {
        var cfg = VibeClientConfig.builder().host("127.0.0.1").port(tcpPort).tlsEnabled(false)
                .deviceId("fixture-content-live").storageDir(clientDir).build();
        try (var client = new VibeClient(cfg)) {
            var events = new LinkedBlockingQueue<ConversationEventPayload>();
            client.addListener(new VibeClientListener() {
                @Override public void onMessageReceived(ConversationEventPayload event) {
                    if (event.eventType() == ConversationEventPayload.EVENT_MESSAGE_SENT ||
                        event.eventType() == ConversationEventPayload.EVENT_MESSAGE_EDITED ||
                        event.eventType() == ConversationEventPayload.EVENT_MESSAGE_DELETED) events.offer(event);
                }
            });
            client.start().get(5, TimeUnit.SECONDS);
            var auth = client.register("contentlive","fixture-pass","Content","Fixture","").get(5,TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(client.createConversation(ConversationType.GROUP,"Live content",List.of(auth.userId()))
                    .get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
            var conversation = client.storage().getAllConversations().getFirst().conversationId();
            assertThat(client.sendMessage(conversation,"original receipt identity",null)
                    .get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
            var sent = events.poll(5,TimeUnit.SECONDS);
            assertThat(sent).isNotNull();
            var msg = MessageSentEvent.decode(sent.eventId(),conversation,sent.seqNumber(),
                    sent.senderUserId(),sent.timestamp(),ByteBuffer.wrap(sent.payload()));
            var id = msg.messageId();
            var edit = new com.vibe.domain.command.EditMessageCommand(UUID.randomUUID(),System.currentTimeMillis(),
                    auth.userId(),cfg.deviceId(),"edit-"+UUID.randomUUID(),id,conversation,"edited content");
            var editBytes = edit.encode();
            byte[] editBody = new byte[editBytes.remaining()]; editBytes.get(editBody);
            var editFrame = com.vibe.protocol.Frame.create(FrameType.COMMAND,900001L,
                    new CommandPayload(CommandType.EDIT_MESSAGE,edit.clientMessageId(),conversation,editBody).encode());
            assertThat(CommandResultPayload.decode(client.sendRequest(editFrame,900001L).get(5,TimeUnit.SECONDS)
                    .payload().duplicate()).isSuccess()).isTrue();
            var edited = events.poll(5,TimeUnit.SECONDS);
            assertThat(edited).isNotNull();
            assertThat(edited.eventType()).isEqualTo(ConversationEventPayload.EVENT_MESSAGE_EDITED);
            var afterEdit = client.storage().getMessages(conversation,10,0).getFirst();
            long editCursor = client.storage().getConversation(conversation).orElseThrow().lastSeq();
            var deletion = new com.vibe.domain.command.DeleteMessageCommand(UUID.randomUUID(),System.currentTimeMillis(),
                    auth.userId(),cfg.deviceId(),"delete-"+UUID.randomUUID(),id,conversation);
            var deleteBytes = deletion.encode();
            byte[] deleteBody = new byte[deleteBytes.remaining()]; deleteBytes.get(deleteBody);
            var deleteFrame = com.vibe.protocol.Frame.create(FrameType.COMMAND,900002L,
                    new CommandPayload(CommandType.DELETE_MESSAGE,deletion.clientMessageId(),conversation,deleteBody).encode());
            assertThat(CommandResultPayload.decode(client.sendRequest(deleteFrame,900002L).get(5,TimeUnit.SECONDS)
                    .payload().duplicate()).isSuccess()).isTrue();
            var deleted = events.poll(5,TimeUnit.SECONDS);
            assertThat(deleted).isNotNull();
            assertThat(deleted.eventType()).isEqualTo(ConversationEventPayload.EVENT_MESSAGE_DELETED);
            var db = client.storage().databasePath();
            String dbName=db.getFileName().toString();
            try (var reopened = new com.vibe.sdk.storage.SqliteClientStorage(db.getParent(),dbName.substring(0,dbName.length()-3))) {
                var afterDelete = reopened.getMessages(conversation,10,0).getFirst();
                long deleteCursor = reopened.getConversation(conversation).orElseThrow().lastSeq();
                assertSoftly(soft -> {
                    soft.assertThat(afterEdit.content()).as("live edit rendered").isEqualTo("edited content");
                    soft.assertThat(editCursor).as("edit cursor committed before listener").isEqualTo(edited.seqNumber());
                    soft.assertThat(afterDelete.content()).as("durable tombstone after reopen").isEqualTo("[Message deleted]");
                    soft.assertThat(afterDelete.seqNumber()).as("immutable send sequence").isEqualTo(sent.seqNumber());
                    soft.assertThat(deleteCursor)
                            .as("delete cursor committed before listener").isEqualTo(deleted.seqNumber());
                    soft.assertThat(afterDelete.attachmentId()).isNull();
                });
            }
            // Original receipt identity remains available to the existing outbox
            // settlement path, not overwritten by presentation edits.
            try (var conn=DriverManager.getConnection("jdbc:sqlite:"+db.toAbsolutePath());
                 var query=conn.prepareStatement("SELECT content FROM messages WHERE message_id=?")) {
                query.setString(1,id.toString());
                try (var result=query.executeQuery()) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getString(1)).isEqualTo("original receipt identity");
                }
            }
        }
    }

    @Test
    void replyIdentitySurvivesNativeDeliveryAndSqliteReopen(@TempDir Path clientDir) throws Exception {
        var cfg=VibeClientConfig.builder().host("127.0.0.1").port(tcpPort).tlsEnabled(false)
                .deviceId("fixture-reply-identity").storageDir(clientDir).build();
        try (var client=new VibeClient(cfg)) {
            var events=new LinkedBlockingQueue<ConversationEventPayload>();
            client.addListener(new VibeClientListener() {
                @Override public void onMessageReceived(ConversationEventPayload event) {
                    if (event.eventType()==ConversationEventPayload.EVENT_MESSAGE_SENT) events.offer(event);
                }
            });
            client.start().get(5,TimeUnit.SECONDS);
            var auth=client.register("replyidentity","fixture-pass","Reply","Fixture","").get(5,TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(client.createConversation(ConversationType.GROUP,"Reply identity",List.of(auth.userId()))
                    .get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
            UUID conv=client.storage().getAllConversations().getFirst().conversationId();
            assertThat(client.sendMessage(conv,"parent",null).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
            var first=events.poll(5,TimeUnit.SECONDS);
            assertThat(first).isNotNull();
            var parent=MessageSentEvent.decode(first.eventId(),conv,first.seqNumber(),first.senderUserId(),
                    first.timestamp(),ByteBuffer.wrap(first.payload()));
            assertThat(client.sendMessage(conv,"reply",null,parent.messageId()).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
            var second=events.poll(5,TimeUnit.SECONDS);
            assertThat(second).isNotNull();
            var reply=MessageSentEvent.decode(second.eventId(),conv,second.seqNumber(),second.senderUserId(),
                    second.timestamp(),ByteBuffer.wrap(second.payload()));
            assertThat(reply.replyToMessageId()).isEqualTo(parent.messageId());
            try (var db=DriverManager.getConnection("jdbc:sqlite:"+client.storage().databasePath().toAbsolutePath());
                 var statement=db.createStatement();
                 var columns=statement.executeQuery("PRAGMA table_info(messages)")) {
                var names=new java.util.HashSet<String>();
                while (columns.next()) names.add(columns.getString("name"));
                assertThat(names).as("native reply identity survives the local durable cache")
                        .contains("reply_to_message_id","reply_identity_known");
                try (var query=db.prepareStatement("SELECT reply_to_message_id,reply_identity_known FROM messages WHERE message_id=?")) {
                    query.setString(1,reply.messageId().toString());
                    try (var row=query.executeQuery()) {
                        assertThat(row.next()).isTrue();
                        assertThat(row.getString(1)).isEqualTo(parent.messageId().toString());
                        assertThat(row.getInt(2)).isEqualTo(1);
                    }
                    query.setString(1,parent.messageId().toString());
                    try (var row=query.executeQuery()) {
                        assertThat(row.next()).isTrue();
                        assertThat(row.getString(1)).isNull();
                        assertThat(row.getInt(2)).isEqualTo(1);
                    }
                }
            }
        }
    }

    @Test
    void selectedContentRefreshReconcilesOfflineEditsWithoutAdvancingCursor(@TempDir Path clientDir) throws Exception {
        var ownerCfg=VibeClientConfig.builder().host("127.0.0.1").port(tcpPort).tlsEnabled(false)
                .deviceId("fixture-content-owner").storageDir(clientDir.resolve("owner")).build();
        var readerCfg=VibeClientConfig.builder().host("127.0.0.1").port(tcpPort).tlsEnabled(false)
                .deviceId("fixture-content-reader").storageDir(clientDir.resolve("reader")).build();
        try (var owner=new VibeClient(ownerCfg)) {
            owner.start().get(5,TimeUnit.SECONDS);
            var auth=owner.register("snapshotreader","fixture-pass","Snapshot","Fixture","").get(5,TimeUnit.SECONDS);
            assertThat(auth.isSuccess()).isTrue();
            assertThat(owner.createConversation(ConversationType.GROUP,"Snapshot fixture",List.of(auth.userId()))
                    .get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
            UUID conv=owner.storage().getAllConversations().getFirst().conversationId();
            UUID parentId, replyId, unchangedId;
            long before;
            try (var reader=new VibeClient(readerCfg)) {
                var events=new LinkedBlockingQueue<ConversationEventPayload>();
                reader.addListener(new VibeClientListener() {
                    @Override public void onMessageReceived(ConversationEventPayload event) {
                        if (event.eventType()==ConversationEventPayload.EVENT_MESSAGE_SENT) events.offer(event);
                    }
                });
                reader.start().get(5,TimeUnit.SECONDS);
                assertThat(reader.login("snapshotreader","fixture-pass").get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                reader.storage().saveConversation(new StoredConversation(conv,ConversationType.GROUP,"Snapshot fixture",1L,0L,0));
                assertThat(owner.sendMessage(conv,"parent original",null).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                var parent=events.poll(5,TimeUnit.SECONDS);
                assertThat(parent).isNotNull();
                parentId=MessageSentEvent.decode(parent.eventId(),conv,parent.seqNumber(),parent.senderUserId(),
                        parent.timestamp(),ByteBuffer.wrap(parent.payload())).messageId();
                assertThat(owner.sendMessage(conv,"reply original",null,parentId).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                var reply=events.poll(5,TimeUnit.SECONDS);
                assertThat(reply).isNotNull();
                replyId=MessageSentEvent.decode(reply.eventId(),conv,reply.seqNumber(),reply.senderUserId(),
                        reply.timestamp(),ByteBuffer.wrap(reply.payload())).messageId();
                assertThat(owner.sendMessage(conv,"unchanged",null).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                var unchanged=events.poll(5,TimeUnit.SECONDS);
                assertThat(unchanged).isNotNull();
                unchangedId=MessageSentEvent.decode(unchanged.eventId(),conv,unchanged.seqNumber(),unchanged.senderUserId(),
                        unchanged.timestamp(),ByteBuffer.wrap(unchanged.payload())).messageId();
                before=reader.storage().getConversation(conv).orElseThrow().lastSeq();
                assertThat(before).isEqualTo(unchanged.seqNumber());
            }
            var edit=new com.vibe.domain.command.EditMessageCommand(UUID.randomUUID(),System.currentTimeMillis(),
                    auth.userId(),ownerCfg.deviceId(),"edit-"+UUID.randomUUID(),replyId,conv,"offline edited");
            var editBytes=edit.encode();
            byte[] editBody=new byte[editBytes.remaining()]; editBytes.get(editBody);
            var editFrame=com.vibe.protocol.Frame.create(FrameType.COMMAND,901001L,
                    new CommandPayload(CommandType.EDIT_MESSAGE,edit.clientMessageId(),conv,editBody).encode());
            assertThat(CommandResultPayload.decode(owner.sendRequest(editFrame,901001L).get(5,TimeUnit.SECONDS)
                    .payload().duplicate()).isSuccess()).isTrue();
            var deletion=new com.vibe.domain.command.DeleteMessageCommand(UUID.randomUUID(),System.currentTimeMillis(),
                    auth.userId(),ownerCfg.deviceId(),"delete-"+UUID.randomUUID(),parentId,conv);
            var deleteBytes=deletion.encode();
            byte[] deleteBody=new byte[deleteBytes.remaining()]; deleteBytes.get(deleteBody);
            var deleteFrame=com.vibe.protocol.Frame.create(FrameType.COMMAND,901002L,
                    new CommandPayload(CommandType.DELETE_MESSAGE,deletion.clientMessageId(),conv,deleteBody).encode());
            assertThat(CommandResultPayload.decode(owner.sendRequest(deleteFrame,901002L).get(5,TimeUnit.SECONDS)
                    .payload().duplicate()).isSuccess()).isTrue();
            try (var reader=new VibeClient(readerCfg)) {
                var errors=new LinkedBlockingQueue<String>();
                reader.addListener(new VibeClientListener() {
                    @Override public void onError(String code,String message) { errors.offer(code); }
                });
                reader.start().get(5,TimeUnit.SECONDS);
                assertThat(reader.login("snapshotreader","fixture-pass").get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                assertThat(reader.storage().getConversation(conv).orElseThrow().lastSeq()).isEqualTo(before);
                assertThat(reader.storage().getMessages(conv,10,0)).extracting(StoredMessage::content)
                        .containsExactly("unchanged","reply original","parent original");
                assertThat(reader.refreshMessageContent(conv,replyId).get(5,TimeUnit.SECONDS)).isTrue();
                assertThat(reader.refreshMessageContent(conv,parentId).get(5,TimeUnit.SECONDS)).isTrue();
                assertThat(reader.refreshMessageContent(conv,unchangedId).get(5,TimeUnit.SECONDS)).isFalse();
                assertThat(errors).as("unmutated selected query is not a user-visible transport error").isEmpty();
                assertThat(reader.storage().getConversation(conv).orElseThrow().lastSeq()).isEqualTo(before);
                var db=reader.storage().databasePath();
                var dbName=db.getFileName().toString();
                try (var reopened=new com.vibe.sdk.storage.SqliteClientStorage(db.getParent(),dbName.substring(0,dbName.length()-3))) {
                    var rows=reopened.getMessages(conv,10,0);
                    assertThat(rows).extracting(StoredMessage::content).containsExactly("unchanged","offline edited","[Message deleted]");
                    assertThat(rows.get(1).replyToMessageId()).isEqualTo(parentId);
                    assertThat(reopened.getConversation(conv).orElseThrow().lastSeq()).isEqualTo(before);
                }
            }
        }
    }

    @Test
    void selectedContentRefreshNeverUsesUnnegotiatedLegacyServer(@TempDir Path clientDir) throws Exception {
        try (ReceiptProxy proxy=new ReceiptProxy(tcpPort,false)) {
            proxy.stripHandshakeCapabilities();
            try (VibeClient client=new VibeClient(proxyConfig(proxy,clientDir,"legacy-content"))) {
                client.start().get(5,TimeUnit.SECONDS);
                var auth=client.register("legacycontent","fixture-pass","Legacy","Fixture","").get(5,TimeUnit.SECONDS);
                assertThat(auth.isSuccess()).isTrue();
                // The real server received a zero-capability request and
                // generated its own acknowledgement. No response is forged.
                assertThat(proxy.observedServerGrant.get(5,TimeUnit.SECONDS)).isZero();
                assertThat(client.createConversation(ConversationType.GROUP,"Legacy fixture",List.of(auth.userId()))
                        .get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                UUID conv=client.storage().getAllConversations().getFirst().conversationId();
                assertThat(client.sendMessage(conv,"legacy original",null).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                var row=client.storage().getMessages(conv,10,0).getFirst();
                assertThat(row.replyIdentityKnown()).isTrue();
                assertThat(client.storage().knowsContentParent(conv,row.messageId())).isTrue();
                long before=client.storage().getConversation(conv).orElseThrow().lastSeq();
                assertThatThrownBy(() -> client.refreshMessageContent(conv,row.messageId()).get(5,TimeUnit.SECONDS))
                        .hasCauseInstanceOf(UnsupportedOperationException.class);
                assertThat(proxy.selectedContentRequests.get()).isZero();
                assertThat(client.storage().getMessages(conv,10,0).getFirst().content()).isEqualTo("legacy original");
                assertThat(client.storage().getConversation(conv).orElseThrow().lastSeq()).isEqualTo(before);
                assertThat(client.sendMessage(conv,"still connected",null).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                assertThat(proxy.selectedContentRequests.get()).isZero();
            }
        }
    }
}
