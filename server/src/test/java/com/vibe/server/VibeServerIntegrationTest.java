package com.vibe.server;

import com.vibe.domain.command.CreateConversationCommand;
import com.vibe.domain.command.EditMessageCommand;
import com.vibe.domain.command.DeleteMessageCommand;
import com.vibe.domain.command.RegisterUserCommand;
import com.vibe.domain.command.SendMessageCommand;
import com.vibe.domain.entity.ConversationType;
import com.vibe.domain.entity.User;
import com.vibe.protocol.ErrorCode;
import com.vibe.protocol.Frame;
import com.vibe.protocol.FrameType;
import com.vibe.protocol.payload.*;
import com.vibe.transport.nio.NioClientTransport;
import com.vibe.transport.nio.NioConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class VibeServerIntegrationTest {

    private VibeServer server;
    private int tcpPort;
    private int wsPort;
    private Path storageDir;

    private static int findFreePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            s.setReuseAddress(true);
            return s.getLocalPort();
        }
    }

    @BeforeEach
    void setUp(@TempDir Path tempDir) throws Exception {
        this.storageDir = tempDir;
        this.tcpPort = findFreePort();
        this.wsPort = findFreePort();

        VibeServerConfig config = VibeServerConfig.builder()
                .mode(VibeServerConfig.ServerMode.STANDALONE)
                .tcpPort(tcpPort)
                .wsPort(wsPort)
                .tlsEnabled(false)
                .storageDir(storageDir)
                .authThreads(2)
                .attachmentThreads(2)
                .reactorWorkers(2)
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
    void testEndToEndTcpClientSessionAndCommandDispatch() throws Exception {
        // Pre-register user in state machine
        UUID regCmdId = UUID.randomUUID();
        String userId = "alice-user-id";
        RegisterUserCommand regCmd = new RegisterUserCommand(
                regCmdId, System.currentTimeMillis(),
                userId, "dev-1", "m1", "alice",
                com.vibe.domain.auth.PasswordHasher.hashPassword("secret123"),
                "Alice", "Bio", "avatar.png"
        );
        server.durabilityAdapter().executeCommand(regCmd, true).get(5, TimeUnit.SECONDS);

        // Connect TCP client using NioClientTransport
        BlockingQueue<Frame> clientFrames = new LinkedBlockingQueue<>();
        NioClientTransport clientTransport = new NioClientTransport();
        clientTransport.start();

        NioConnection clientConn = clientTransport.connect("127.0.0.1", tcpPort, (conn, frame) -> {
            clientFrames.offer(frame);
        }).get(5, TimeUnit.SECONDS);

        assertThat(clientConn.isOpen()).isTrue();

        // 1. Send HANDSHAKE
        HandshakePayload handshakePayload = new HandshakePayload(1, "vibe-client-test", "dev-test-1", 0);
        clientConn.send(Frame.create(FrameType.HANDSHAKE, 101L, handshakePayload.encode()));

        Frame ackFrame = clientFrames.poll(5, TimeUnit.SECONDS);
        assertThat(ackFrame).isNotNull();
        assertThat(ackFrame.type()).isEqualTo(FrameType.HANDSHAKE_ACK);
        assertThat(ackFrame.correlationId()).isEqualTo(101L);

        // 2. Send AUTHENTICATE
        AuthenticatePayload authPayload = AuthenticatePayload.withPassword("alice", "secret123", "dev-test-1");
        clientConn.send(Frame.create(FrameType.AUTHENTICATE, 102L, authPayload.encode()));

        Frame authResultFrame = clientFrames.poll(5, TimeUnit.SECONDS);
        assertThat(authResultFrame).isNotNull();
        assertThat(authResultFrame.type()).isEqualTo(FrameType.AUTH_RESULT);
        assertThat(authResultFrame.correlationId()).isEqualTo(102L);

        AuthResultPayload authResult = AuthResultPayload.decode(authResultFrame.payload().duplicate());
        assertThat(authResult.isSuccess()).isTrue();
        assertThat(authResult.userId()).isEqualTo(userId);
        assertThat(authResult.token()).isNotEmpty();

        // 3. Send COMMAND: Create Conversation
        UUID convId = UUID.randomUUID();
        CreateConversationCommand createConv = new CreateConversationCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                userId, "dev-test-1", "m2", convId, ConversationType.GROUP, "Test Group", List.of(userId)
        );
        ByteBuffer encodedCreate = createConv.encode();
        byte[] createBytes = new byte[encodedCreate.remaining()];
        encodedCreate.get(createBytes);

        CommandPayload cmdPayload1 = new CommandPayload(CommandType.CREATE_CONVERSATION, "m2", convId, createBytes);
        clientConn.send(Frame.create(FrameType.COMMAND, 103L, cmdPayload1.encode()));

        Frame cmdResFrame1 = clientFrames.poll(5, TimeUnit.SECONDS);
        assertThat(cmdResFrame1).isNotNull();
        assertThat(cmdResFrame1.type()).isEqualTo(FrameType.COMMAND_RESULT);
        assertThat(cmdResFrame1.correlationId()).isEqualTo(103L);

        CommandResultPayload res1 = CommandResultPayload.decode(cmdResFrame1.payload().duplicate());
        assertThat(res1.isSuccess()).isTrue();

        // 4. Send COMMAND: Send Message
        UUID msgId = UUID.randomUUID();
        SendMessageCommand sendMsg = new SendMessageCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                userId, "dev-test-1", "m3", msgId, convId, "Hello World from NIO client!", null
        );
        ByteBuffer encodedSend = sendMsg.encode();
        byte[] sendBytes = new byte[encodedSend.remaining()];
        encodedSend.get(sendBytes);

        CommandPayload cmdPayload2 = new CommandPayload(CommandType.SEND_MESSAGE, "m3", convId, sendBytes);
        clientConn.send(Frame.create(FrameType.COMMAND, 104L, cmdPayload2.encode()));

        // We receive the command result AND the conversation event fanout!
        boolean receivedCmdRes = false;
        boolean receivedFanout = false;

        for (int i = 0; i < 2; i++) {
            Frame f = clientFrames.poll(5, TimeUnit.SECONDS);
            assertThat(f).isNotNull();
            if (f.type() == FrameType.COMMAND_RESULT) {
                receivedCmdRes = true;
                CommandResultPayload res2 = CommandResultPayload.decode(f.payload().duplicate());
                assertThat(res2.isSuccess()).isTrue();
                assertThat(res2.assignedSeq()).isEqualTo(1L);
            } else if (f.type() == FrameType.CONVERSATION_EVENT) {
                receivedFanout = true;
                ConversationEventPayload eventPayload = ConversationEventPayload.decode(f.payload().duplicate());
                assertThat(eventPayload.seqNumber()).isEqualTo(1L);
                assertThat(eventPayload.senderUserId()).isEqualTo(userId);
            }
        }

        assertThat(receivedCmdRes).isTrue();
        assertThat(receivedFanout).isTrue();

        clientConn.close();
        clientTransport.close();
    }

    @Test
    void testHttpInspectorEndpoints() throws Exception {
        URI statusUri = URI.create("http://127.0.0.1:" + wsPort + "/api/status");
        HttpURLConnection conn = (HttpURLConnection) statusUri.toURL().openConnection();
        conn.setRequestMethod("GET");
        assertThat(conn.getResponseCode()).isEqualTo(200);

        try (InputStream in = conn.getInputStream()) {
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(json).contains("\"status\":\"UP\"");
            assertThat(json).contains("\"isLeader\":true");
        }

        URI inspectorUri = URI.create("http://127.0.0.1:" + wsPort + "/api/inspector");
        HttpURLConnection inspConn = (HttpURLConnection) inspectorUri.toURL().openConnection();
        inspConn.setRequestMethod("GET");
        assertThat(inspConn.getResponseCode()).isEqualTo(200);

        try (InputStream in = inspConn.getInputStream()) {
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(json).contains("\"stateMachine\"");
            assertThat(json).contains("\"delivery\"");
        }
    }

    @Test
    void testLegacyDataImport(@TempDir Path legacyDir) throws Exception {
        // Create mock legacy data files
        Files.writeString(legacyDir.resolve("userInfo.txt"),
                "alice | pw123 | pic.png | Hello world\n" +
                "bob | pw456 | pic2.png | Hey there\n");

        Files.writeString(legacyDir.resolve("friends.txt"),
                "alice | bob\n");

        Files.writeString(legacyDir.resolve("msgs.txt"),
                "alice | bob | Hello Bob!-1#S# ; Hey Alice!-2#R#\n");

        LegacyDataImporter importer = new LegacyDataImporter(server.durabilityAdapter());
        LegacyDataImporter.ImportReport report = importer.importData(legacyDir);

        assertThat(report.usersImported()).isEqualTo(2);
        assertThat(report.friendshipsImported()).isGreaterThanOrEqualTo(1);
        assertThat(report.messagesImported()).isEqualTo(2);

        User alice = server.stateMachine().getUserByUsername("alice");
        assertThat(alice).isNotNull();
        assertThat(alice.bio()).isEqualTo("Hello world");
    }

    @Test
    void selectedContentSnapshotReconcilesKnownParentWithoutAdvancingCursor() throws Exception {
        String user = "snapshot-user";
        server.durabilityAdapter().executeCommand(new RegisterUserCommand(UUID.randomUUID(), 10L,
                user, "dev", "register-snapshot", "snapshot",
                com.vibe.domain.auth.PasswordHasher.hashPassword("secret123"), "Snapshot", "", ""),
                true).get(5, TimeUnit.SECONDS);
        UUID conv = UUID.randomUUID(), parent = UUID.randomUUID();
        assertThat(server.durabilityAdapter().executeCommand(new CreateConversationCommand(UUID.randomUUID(),
                11L, user, "dev", "snapshot-create", conv, ConversationType.GROUP,
                "Snapshot group", List.of(user)), true).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        assertThat(server.durabilityAdapter().executeCommand(new SendMessageCommand(UUID.randomUUID(),
                12L, user, "dev", "snapshot-send", parent, conv, "Original", null),
                true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(1);

        NioClientTransport transport = new NioClientTransport();
        transport.start();
        try {
            BlockingQueue<Frame> initial = new LinkedBlockingQueue<>();
            NioConnection first = snapshotClient(transport, initial, "snapshot-old",
                    HandshakeAckPayload.CAP_SELECTED_CONTENT_SNAPSHOT);
            first.send(Frame.create(FrameType.SUBSCRIBE, 201L, new SubscribePayload(conv, 0L, 10).encode()));
            Frame original = initial.poll(5, TimeUnit.SECONDS);
            assertThat(original).isNotNull();
            assertThat(original.type()).isEqualTo(FrameType.CONVERSATION_EVENT);
            assertThat(ConversationEventPayload.decode(original.payload().duplicate()).seqNumber()).isEqualTo(1);
            first.close();

            assertThat(server.durabilityAdapter().executeCommand(new EditMessageCommand(UUID.randomUUID(),
                    9L, user, "dev", "snapshot-edit", parent, conv, "Edited"),
                    true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(2);

            BlockingQueue<Frame> frames = new LinkedBlockingQueue<>();
            NioConnection second = snapshotClient(transport, frames, "snapshot-new",
                    HandshakeAckPayload.CAP_SELECTED_CONTENT_SNAPSHOT);
            var session = server.deliveryEngine().sessionRegistry().getSessionsForUser(user).stream()
                    .filter(item -> item.deviceId().equals("snapshot-new")).findFirst().orElseThrow();
            assertThat(session.getCursor(conv)).isZero();
            second.send(Frame.create(FrameType.SUBSCRIBE, 209L,
                    new SubscribePayload(conv, Long.MAX_VALUE, 100).encode()));
            second.send(Frame.create(FrameType.HEARTBEAT, 210L, null));
            Frame settled = frames.poll(5, TimeUnit.SECONDS);
            assertThat(settled).isNotNull();
            assertThat(settled.type()).isEqualTo(FrameType.HEARTBEAT);
            assertThat(settled.correlationId()).isEqualTo(210L);
            assertThat(session.getCursor(conv)).isZero();
            second.send(Frame.create(FrameType.CONTENT_SNAPSHOT_REQUEST, 202L,
                    new ContentSnapshotRequestPayload(conv, parent).encode()));
            Frame answer = frames.poll(5, TimeUnit.SECONDS);
            assertThat(answer).isNotNull();
            assertThat(answer.type()).isEqualTo(FrameType.CONTENT_SNAPSHOT_RESULT);
            assertThat(answer.correlationId()).isEqualTo(202L);
            var edited = ContentSnapshotPayload.decode(answer.payload().duplicate());
            assertThat(edited.conversationId()).isEqualTo(conv);
            assertThat(edited.messageId()).isEqualTo(parent);
            assertThat(edited.sendSeq()).isEqualTo(1);
            assertThat(edited.mutationSeq()).isEqualTo(2);
            assertThat(edited.content()).isEqualTo("Edited");
            assertThat(edited.deleted()).isFalse();
            assertThat(session.getCursor(conv)).isZero();

            assertThat(server.durabilityAdapter().executeCommand(new DeleteMessageCommand(UUID.randomUUID(),
                    8L, user, "dev", "snapshot-delete", parent, conv),
                    true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(3);
            second.send(Frame.create(FrameType.CONTENT_SNAPSHOT_REQUEST, 203L,
                    new ContentSnapshotRequestPayload(conv, parent).encode()));
            Frame deletion = frames.poll(5, TimeUnit.SECONDS);
            assertThat(deletion).isNotNull();
            assertThat(deletion.type()).isEqualTo(FrameType.CONTENT_SNAPSHOT_RESULT);
            var tombstone = ContentSnapshotPayload.decode(deletion.payload().duplicate());
            assertThat(tombstone.sendSeq()).isEqualTo(1);
            assertThat(tombstone.mutationSeq()).isEqualTo(3);
            assertThat(tombstone.deleted()).isTrue();
            assertThat(tombstone.content()).isEmpty();
            assertThat(session.getCursor(conv)).isZero();

            second.send(Frame.create(FrameType.CONTENT_SNAPSHOT_REQUEST, 204L,
                    new ContentSnapshotRequestPayload(UUID.randomUUID(), parent).encode()));
            Frame unavailable = frames.poll(5, TimeUnit.SECONDS);
            assertThat(unavailable).isNotNull();
            assertThat(unavailable.type()).isEqualTo(FrameType.ERROR);
            assertThat(ErrorPayload.decode(unavailable.payload().duplicate()).resolveErrorCode())
                    .isEqualTo(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND);
            second.send(Frame.create(FrameType.CONTENT_SNAPSHOT_REQUEST, 205L, ByteBuffer.allocate(31)));
            Frame malformed = frames.poll(5, TimeUnit.SECONDS);
            assertThat(malformed).isNotNull();
            assertThat(malformed.type()).isEqualTo(FrameType.ERROR);
            assertThat(ErrorPayload.decode(malformed.payload().duplicate()).resolveErrorCode())
                    .isEqualTo(ErrorCode.PROTOCOL_DECODING_FAILURE);
            second.close();

            BlockingQueue<Frame> legacy = new LinkedBlockingQueue<>();
            NioConnection noCapability = snapshotClient(transport, legacy, "snapshot-legacy", 0);
            noCapability.send(Frame.create(FrameType.CONTENT_SNAPSHOT_REQUEST, 206L,
                    new ContentSnapshotRequestPayload(conv, parent).encode()));
            Frame denied = legacy.poll(5, TimeUnit.SECONDS);
            assertThat(denied).isNotNull();
            assertThat(denied.type()).isEqualTo(FrameType.ERROR);
            assertThat(ErrorPayload.decode(denied.payload().duplicate()).resolveErrorCode())
                    .isEqualTo(ErrorCode.PROTOCOL_INVALID_STATE);
            noCapability.close();
        } finally {
            transport.close();
        }
    }


    @Test
    void authenticatedSubscribeCannotReplayMessagesBeforeRestrictedJoin() throws Exception {
        String reader = "snapshot-user", writer = "history-owner";
        String hash = com.vibe.domain.auth.PasswordHasher.hashPassword("secret123");
        for (String user : List.of(reader, writer)) {
            assertThat(server.durabilityAdapter().executeCommand(new RegisterUserCommand(
                    UUID.randomUUID(), 1L, user, "dev", "register", user.equals(reader) ? "snapshot" : "owner",
                    hash, user, "", ""), true).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        }
        UUID conv = UUID.randomUUID();
        assertThat(server.durabilityAdapter().executeCommand(new CreateConversationCommand(
                UUID.randomUUID(), 2L, writer, "dev", "create", conv, ConversationType.GROUP,
                "History", List.of(writer)), true).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        server.durabilityAdapter().stateMachine().getConversation(conv).setHistoryVisibility(
                com.vibe.domain.entity.HistoryVisibility.FROM_JOIN);
        assertThat(server.durabilityAdapter().executeCommand(new SendMessageCommand(
                UUID.randomUUID(), 3L, writer, "dev", "hidden", UUID.randomUUID(), conv,
                "before join", null), true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(1);
        assertThat(server.durabilityAdapter().executeCommand(new com.vibe.domain.command.AddMemberCommand(
                UUID.randomUUID(), 4L, writer, "dev", "join", conv, reader,
                com.vibe.domain.entity.MemberRole.MEMBER), true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(2);
        assertThat(server.durabilityAdapter().executeCommand(new SendMessageCommand(
                UUID.randomUUID(), 5L, writer, "dev", "visible", UUID.randomUUID(), conv,
                "after join", null), true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(3);
        NioClientTransport transport = new NioClientTransport();
        transport.start();
        try {
            BlockingQueue<Frame> frames = new LinkedBlockingQueue<>();
            NioConnection client = snapshotClient(transport, frames, "history-reader", 0);
            client.send(Frame.create(FrameType.SUBSCRIBE, 301L, new SubscribePayload(conv, 0L, 1).encode()));
            Frame delivered = frames.poll(5, TimeUnit.SECONDS);
            assertThat(delivered).isNotNull();
            assertThat(delivered.type()).isEqualTo(FrameType.CONVERSATION_EVENT);
            assertThat(ConversationEventPayload.decode(delivered.payload().duplicate()).seqNumber()).isEqualTo(3L);
            client.send(Frame.create(FrameType.HEARTBEAT, 302L, null));
            Frame heartbeat = frames.poll(5, TimeUnit.SECONDS);
            assertThat(heartbeat).isNotNull();
            assertThat(heartbeat.type()).isEqualTo(FrameType.HEARTBEAT);
            assertThat(heartbeat.correlationId()).isEqualTo(302L);
            client.close();
        } finally {
            transport.close();
        }
    }

    @Test
    void negotiatedReplayCarriesVersionedContentInTheSameSendFrame() throws Exception {
        String user = "snapshot-user";
        assertThat(server.durabilityAdapter().executeCommand(new RegisterUserCommand(UUID.randomUUID(), 10L,
                user, "dev", "register-replay", "snapshot",
                com.vibe.domain.auth.PasswordHasher.hashPassword("secret123"), "Snapshot", "", ""),
                true).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        UUID conv = UUID.randomUUID(), edited = UUID.randomUUID(), deleted = UUID.randomUUID(), plain = UUID.randomUUID();
        assertThat(server.durabilityAdapter().executeCommand(new CreateConversationCommand(UUID.randomUUID(),
                11L, user, "dev", "replay-create", conv, ConversationType.GROUP,
                "Replay", List.of(user)), true).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        for (UUID parent : List.of(edited, deleted, plain)) {
            assertThat(server.durabilityAdapter().executeCommand(new SendMessageCommand(UUID.randomUUID(),
                    12L, user, "dev", "send-" + parent, parent, conv, "Original", null),
                    true).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        }
        assertThat(server.durabilityAdapter().executeCommand(new EditMessageCommand(UUID.randomUUID(),
                9L, user, "dev", "edit-replay", edited, conv, "Edited"),
                true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(4);
        assertThat(server.durabilityAdapter().executeCommand(new DeleteMessageCommand(UUID.randomUUID(),
                8L, user, "dev", "delete-replay", deleted, conv),
                true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(5);
        NioClientTransport transport = new NioClientTransport();
        transport.start();
        try {
            for (int capability : new int[] {HandshakeAckPayload.CAP_SELECTED_CONTENT_SNAPSHOT,
                    HandshakeAckPayload.CAP_SELECTED_CONTENT_SNAPSHOT | HandshakeAckPayload.CAP_REPLAY_CONTENT}) {
                boolean extended = (capability & HandshakeAckPayload.CAP_REPLAY_CONTENT) != 0;
                String device = "replay-" + capability;
                BlockingQueue<Frame> frames = new LinkedBlockingQueue<>();
                NioConnection client = snapshotClient(transport, frames, device, capability);
                client.send(Frame.create(FrameType.SUBSCRIBE, 301L, new SubscribePayload(conv, 0L, 10).encode()));
                for (int index = 0; index < 3; index++) {
                    Frame delivered = frames.poll(5, TimeUnit.SECONDS);
                    assertThat(delivered).isNotNull();
                    assertThat(delivered.type()).isEqualTo(FrameType.CONVERSATION_EVENT);
                    var event = ConversationEventPayload.decode(delivered.payload().duplicate());
                    assertThat(event.seqNumber()).isEqualTo(index + 1L);
                    var body = ByteBuffer.wrap(event.payload());
                    var send = com.vibe.domain.event.MessageSentEvent.decode(event.eventId(), event.conversationId(),
                            event.seqNumber(), event.senderUserId(), event.timestamp(), body);
                    assertThat(send.messageId()).isEqualTo(List.of(edited, deleted, plain).get(index));
                    assertThat(send.content()).isEqualTo(List.of("Edited", "[Message deleted]", "Original").get(index));
                    if (extended && index < 2) {
                        var mutation = ContentSnapshotPayload.decode(body);
                        assertThat(mutation.sendSeq()).isEqualTo(index + 1L);
                        assertThat(mutation.mutationSeq()).isEqualTo(index + 4L);
                        assertThat(mutation.messageId()).isEqualTo(send.messageId());
                        assertThat(mutation.senderUserId()).isEqualTo(user);
                        assertThat(mutation.mutationActorUserId()).isEqualTo(user);
                        assertThat(mutation.deleted()).isEqualTo(index == 1);
                        assertThat(mutation.content()).isEqualTo(index == 1 ? "" : "Edited");
                    } else {
                        assertThat(body.hasRemaining()).isFalse();
                    }
                }
                client.send(Frame.create(FrameType.HEARTBEAT, 302L, null));
                assertThat(frames.poll(5, TimeUnit.SECONDS).type()).isEqualTo(FrameType.HEARTBEAT);
                var session = server.deliveryEngine().sessionRegistry().getSessionsForUser(user).stream()
                        .filter(item -> item.deviceId().equals(device)).findFirst().orElseThrow();
                assertThat(session.getCursor(conv)).isEqualTo(3);
                client.close();
            }
        } finally {
            transport.close();
        }
    }


    @Test
    void negotiatedReplayPagesCoverSparseHistoryWithStableFenceAndNoImplicitCursor() throws Exception {
        String user = "snapshot-user";
        assertThat(server.durabilityAdapter().executeCommand(new RegisterUserCommand(UUID.randomUUID(), 10L,
                user, "dev", "register-page", "snapshot",
                com.vibe.domain.auth.PasswordHasher.hashPassword("secret123"), "Snapshot", "", ""),
                true).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        UUID conv = UUID.randomUUID(), first = UUID.randomUUID();
        assertThat(server.durabilityAdapter().executeCommand(new CreateConversationCommand(UUID.randomUUID(),
                11L, user, "dev", "page-create", conv, ConversationType.GROUP, "Paged", List.of(user)),
                true).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        assertThat(server.durabilityAdapter().executeCommand(new SendMessageCommand(UUID.randomUUID(),
                12L, user, "dev", "page-first", first, conv, "Original", null),
                true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(1L);
        assertThat(server.durabilityAdapter().executeCommand(new EditMessageCommand(UUID.randomUUID(),
                13L, user, "dev", "page-edit", first, conv, "Edited"),
                true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(2L);
        for (int i = 0; i < 102; i++) {
            assertThat(server.durabilityAdapter().executeCommand(new SendMessageCommand(UUID.randomUUID(),
                    14L+i, user, "dev", "page-" + i, UUID.randomUUID(), conv, "Message " + i, null),
                    true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(3L+i);
        }
        try (NioClientTransport transport = new NioClientTransport()) {
            transport.start();
            BlockingQueue<Frame> frames = new LinkedBlockingQueue<>();
            NioConnection client = snapshotClient(transport, frames, "paged", HandshakeAckPayload.CAP_REPLAY_PAGE);
            client.send(Frame.create(FrameType.REPLAY_PAGE_REQUEST, 301L,
                    new ReplayPageRequestPayload(conv, 0, 0, 100).encode()));
            var left = new java.util.ArrayList<Long>();
            for (int i = 0; i < 100; i++) left.add(pageEventSequence(frames, 301L, conv));
            assertThat(left).containsExactlyElementsOf(java.util.stream.LongStream.concat(
                    java.util.stream.LongStream.of(1L), java.util.stream.LongStream.rangeClosed(3L, 101L))
                    .boxed().toList());
            var firstReceipt = pageReceipt(frames, 301L);
            assertThat(firstReceipt).isEqualTo(new ReplayPageResultPayload(conv, 0, 104, 101, 100, true));

            // Append a send beyond the captured fence, which must not leak
            // into the remainder of the already bounded catch-up.
            assertThat(server.durabilityAdapter().executeCommand(new SendMessageCommand(UUID.randomUUID(),
                    200L, user, "dev", "beyond-page", UUID.randomUUID(), conv, "Later", null),
                    true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(105L);
            client.send(Frame.create(FrameType.REPLAY_PAGE_REQUEST, 302L,
                    new ReplayPageRequestPayload(conv, firstReceipt.nextAfterSeq(), firstReceipt.watermark(), 100).encode()));
            assertThat(List.of(pageEventSequence(frames,302L,conv), pageEventSequence(frames,302L,conv),
                    pageEventSequence(frames,302L,conv))).containsExactly(102L,103L,104L);
            assertThat(pageReceipt(frames,302L)).isEqualTo(new ReplayPageResultPayload(conv,101,104,104,3,false));

            client.send(Frame.create(FrameType.REPLAY_PAGE_REQUEST, 303L,
                    new ReplayPageRequestPayload(conv,104,104,100).encode()));
            assertThat(pageReceipt(frames,303L)).isEqualTo(new ReplayPageResultPayload(conv,104,104,104,0,false));
            client.send(Frame.create(FrameType.REPLAY_PAGE_REQUEST, 304L,
                    new ReplayPageRequestPayload(conv,104,0,100).encode()));
            assertThat(pageEventSequence(frames,304L,conv)).isEqualTo(105L);
            assertThat(pageReceipt(frames,304L)).isEqualTo(new ReplayPageResultPayload(conv,104,105,105,1,false));
            var session = server.deliveryEngine().sessionRegistry().getSessionsForUser(user).stream()
                    .filter(item -> item.deviceId().equals("paged")).findFirst().orElseThrow();
            assertThat(session.getCursor(conv)).isZero();
            assertThat(server.durabilityAdapter().stateMachine().getConversation(conv)
                    .getMember(user).lastDeliveredSeq()).isZero();
            client.send(Frame.create(FrameType.REPLAY_PAGE_REQUEST, 305L,
                    new ReplayPageRequestPayload(UUID.randomUUID(),0,0,100).encode()));
            var error = frames.poll(5,TimeUnit.SECONDS);
            assertThat(error).isNotNull();
            assertThat(error.type()).isEqualTo(FrameType.ERROR);
            assertThat(error.correlationId()).isEqualTo(305L);
            assertThat(ErrorPayload.decode(error.payload().duplicate()).resolveErrorCode())
                    .isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER);
            client.close();

            BlockingQueue<Frame> legacyFrames = new LinkedBlockingQueue<>();
            NioConnection legacy = snapshotClient(transport, legacyFrames, "legacy-page", 0);
            legacy.send(Frame.create(FrameType.REPLAY_PAGE_REQUEST, 306L,
                    new ReplayPageRequestPayload(conv,0,0,100).encode()));
            var rejected = legacyFrames.poll(5,TimeUnit.SECONDS);
            assertThat(rejected).isNotNull();
            assertThat(rejected.type()).isEqualTo(FrameType.ERROR);
            assertThat(rejected.correlationId()).isEqualTo(306L);
            assertThat(ErrorPayload.decode(rejected.payload().duplicate()).resolveErrorCode())
                    .isEqualTo(ErrorCode.PROTOCOL_INVALID_STATE);
            legacy.close();
        }
    }

    @Test
    void identityReplayPagePreservesOriginalSenderDigestWithoutDisclosingItToRecipients() throws Exception {
        String sender = "snapshot-user", recipient = "recipient-user";
        for (String user : List.of(sender, recipient)) {
            String username = user.equals(sender) ? "snapshot" : "recipient";
            assertThat(server.durabilityAdapter().executeCommand(new RegisterUserCommand(UUID.randomUUID(),10L,
                    user,"dev","register-"+user,username,
                    com.vibe.domain.auth.PasswordHasher.hashPassword("secret123"),user,"",""),
                    true).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
        }
        UUID conv = UUID.randomUUID(), edited = UUID.randomUUID(), deleted = UUID.randomUUID();
        assertThat(server.durabilityAdapter().executeCommand(new CreateConversationCommand(UUID.randomUUID(),
                11L,sender,"dev","identity-create",conv,ConversationType.GROUP,"Identity",List.of(sender,recipient)),
                true).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
        var original = new SendMessageCommand(UUID.randomUUID(),12L,sender,"dev","original-1",edited,conv,"Before edit",null);
        var original2 = new SendMessageCommand(UUID.randomUUID(),13L,sender,"dev","original-2",deleted,conv,"Before deletion",null);
        for (var cmd : List.of(original, original2)) {
            assertThat(server.durabilityAdapter().executeCommand(cmd,true).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
        }
        assertThat(server.durabilityAdapter().executeCommand(new EditMessageCommand(UUID.randomUUID(),14L,
                sender,"dev","change",edited,conv,"After edit"),true).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
        assertThat(server.durabilityAdapter().executeCommand(new DeleteMessageCommand(UUID.randomUUID(),15L,
                sender,"dev","remove",deleted,conv),true).get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
        int capabilities = HandshakeAckPayload.CAP_REPLAY_PAGE | HandshakeAckPayload.CAP_REPLAY_CONTENT |
                HandshakeAckPayload.CAP_REPLAY_PAGE_IDENTITY;
        try (NioClientTransport transport = new NioClientTransport()) {
            transport.start();
            for (String user : List.of(sender,recipient)) {
                boolean own = user.equals(sender);
                var frames = new LinkedBlockingQueue<Frame>();
                NioConnection client = snapshotClient(transport,frames,"identity-"+user,
                        capabilities,capabilities,own ? "snapshot" : "recipient");
                client.send(Frame.create(FrameType.REPLAY_PAGE_REQUEST,401L,
                        new ReplayPageRequestPayload(conv,0,0,100).encode()));
                for (int i = 0; i < 2; i++) {
                    Frame frame = frames.poll(5,TimeUnit.SECONDS);
                    assertThat(frame).isNotNull();
                    assertThat(frame.type()).isEqualTo(FrameType.REPLAY_PAGE_ROW);
                    assertThat(frame.correlationId()).isEqualTo(401L);
                    var row = ReplayPageRowPayload.decode(frame.payload().duplicate());
                    var send = row.send();
                    var body = com.vibe.domain.event.MessageSentEvent.decode(send.eventId(),send.conversationId(),
                            send.seqNumber(),send.senderUserId(),send.timestamp(),ByteBuffer.wrap(send.payload()));
                    assertThat(body.messageId()).isEqualTo(i == 0 ? edited : deleted);
                    assertThat(body.clientMessageId()).isEqualTo(i == 0 ? "original-1" : "original-2");
                    assertThat(body.content()).isEqualTo(i == 0 ? "After edit" : "[Message deleted]");
                    assertThat(row.mutation().deleted()).isEqualTo(i == 1);
                    assertThat(row.originalSendDigest()).isEqualTo(own
                            ? com.vibe.domain.command.OriginalSendIdentity.digest(i == 0 ? original : original2) : null);
                }
                assertThat(pageReceipt(frames,401L)).isEqualTo(new ReplayPageResultPayload(conv,0,4,2,2,false));
                var session = server.deliveryEngine().sessionRegistry().getSessionsForUser(user).stream()
                        .filter(item -> item.deviceId().equals("identity-"+user)).findFirst().orElseThrow();
                assertThat(session.getCursor(conv)).isZero();
                client.close();
            }
            // Without both prerequisite capabilities, the new layout is not granted.
            var frames = new LinkedBlockingQueue<Frame>();
            var legacy = snapshotClient(transport,frames,"incomplete-identity",
                    HandshakeAckPayload.CAP_REPLAY_PAGE_IDENTITY,0,"snapshot");
            legacy.close();
        }
    }

    private static long pageEventSequence(BlockingQueue<Frame> frames, long correlation, UUID conv) throws Exception {
        var event = frames.poll(5,TimeUnit.SECONDS);
        assertThat(event).isNotNull();
        assertThat(event.type()).isEqualTo(FrameType.CONVERSATION_EVENT);
        assertThat(event.correlationId()).isEqualTo(correlation);
        var payload = ConversationEventPayload.decode(event.payload().duplicate());
        assertThat(payload.conversationId()).isEqualTo(conv);
        assertThat(payload.eventType()).isEqualTo(ConversationEventPayload.EVENT_MESSAGE_SENT);
        return payload.seqNumber();
    }

    private static ReplayPageResultPayload pageReceipt(BlockingQueue<Frame> frames, long correlation) throws Exception {
        var frame = frames.poll(5,TimeUnit.SECONDS);
        assertThat(frame).isNotNull();
        assertThat(frame.type()).isEqualTo(FrameType.REPLAY_PAGE_RESULT);
        assertThat(frame.correlationId()).isEqualTo(correlation);
        return ReplayPageResultPayload.decode(frame.payload().duplicate());
    }

    private NioConnection snapshotClient(NioClientTransport transport, BlockingQueue<Frame> frames,
                                         String device, int capabilities) throws Exception {
        return snapshotClient(transport, frames, device, capabilities, capabilities, "snapshot");
    }

    private NioConnection snapshotClient(NioClientTransport transport, BlockingQueue<Frame> frames,
                                         String device, int capabilities, int expected, String username) throws Exception {
        NioConnection conn = transport.connect("127.0.0.1", tcpPort, (c, frame) ->
                frames.offer(frame)).get(5, TimeUnit.SECONDS);
        conn.send(Frame.create(FrameType.HANDSHAKE, 101L,
                new HandshakePayload(1, "snapshot-test", device, capabilities).encode()));
        Frame ack = frames.poll(5, TimeUnit.SECONDS);
        assertThat(ack).isNotNull();
        assertThat(ack.type()).isEqualTo(FrameType.HANDSHAKE_ACK);
        assertThat(HandshakeAckPayload.decode(ack.payload().duplicate()).grantedCapabilities())
                .isEqualTo(expected);
        conn.send(Frame.create(FrameType.AUTHENTICATE, 102L,
                AuthenticatePayload.withPassword(username, "secret123", device).encode()));
        Frame auth = frames.poll(5, TimeUnit.SECONDS);
        assertThat(auth).isNotNull();
        assertThat(auth.type()).isEqualTo(FrameType.AUTH_RESULT);
        assertThat(AuthResultPayload.decode(auth.payload().duplicate()).isSuccess()).isTrue();
        return conn;
    }
}
