package com.vibe.sdk.client;

import com.vibe.domain.command.*;
import com.vibe.domain.entity.AttachmentInfo;
import com.vibe.domain.entity.ConversationType;
import com.vibe.domain.event.MessageSentEvent;
import com.vibe.domain.event.MessageEditedEvent;
import com.vibe.domain.event.MessageDeletedEvent;
import com.vibe.protocol.Frame;
import com.vibe.protocol.FrameType;
import com.vibe.protocol.payload.*;
import com.vibe.sdk.config.VibeClientConfig;
import com.vibe.sdk.storage.*;
import com.vibe.transport.nio.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32C;

/**
 * Production Java Client SDK for the Vibe Social Network.
 * Handles non-blocking multiplexed transport, TLS, reconnect with exponential backoff,
 * offline outbox queuing, SQLite cache, and real-time event distribution.
 */
public final class VibeClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(VibeClient.class);
    public static final int ATTACHMENT_CHUNK_SIZE = 64 * 1024;

    private final VibeClientConfig config;
    private final NioClientTransport transport;
    // Each authenticated account/server/device tuple owns a separate database.
    // Async operations capture the immutable session rather than a mutable cache.
    record LocalSession(String userId, String username, String token, SqliteClientStorage storage) {}
    record DeliveryEpoch(LocalSession session, long generation) {}
    private final Map<String, SqliteClientStorage> accountStores = new HashMap<>();
    private final OutboxProcessor outboxProcessor;

    private final List<VibeClientListener> listeners = new CopyOnWriteArrayList<>();
    private final ExecutorService settlementNotifications = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "vibe-outbox-notifications");
        thread.setDaemon(true);
        return thread;
    });
    private final ConcurrentMap<Long, CompletableFuture<Frame>> pendingRequests = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, CompletableFuture<Path>> activeDownloads = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, AttachmentProgressListener> downloadListeners = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Long> downloadBytesReceived = new ConcurrentHashMap<>();

    private final AtomicLong correlationSeq = new AtomicLong(1);
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "vibe-client-scheduler");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean connecting = new AtomicBoolean(false);

    private volatile TransportConnection connection;
    private volatile ConnectionState connectionState = ConnectionState.CLOSED;
    private volatile LocalSession session;
    private volatile TransportConnection authenticatedConnection;
    private long authGeneration;
    private int negotiatedCapabilities;
    private final Set<Long> selectedContentRequests = ConcurrentHashMap.newKeySet();
    private boolean authenticationInFlight;
    private volatile int reconnectAttempts = 0;

    public VibeClient(VibeClientConfig config) throws SQLException, IOException {
        this(config, () -> {});
    }

    // Package-local lifecycle seam used to coordinate deterministic drain-exit tests.
    VibeClient(VibeClientConfig config, Runnable beforeDrainRelease) throws SQLException, IOException {
        this.config = config;
        this.transport = new NioClientTransport(config.sslContext(), Executors.newVirtualThreadPerTaskExecutor());
        this.outboxProcessor = new OutboxProcessor(this, beforeDrainRelease);
    }

    private static void hashField(MessageDigest digest, String field) {
        byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }

    // Length-prefixed identity fields avoid delimiter ambiguity. Do not open
    // or automatically migrate the old device-only database: its account
    // provenance is not known.
    private SqliteClientStorage accountStorage(String userId) throws SQLException, IOException {
        final String key;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            hashField(digest, config.host().toLowerCase(Locale.ROOT));
            hashField(digest, Integer.toString(config.port()));
            hashField(digest, Boolean.toString(config.tlsEnabled()));
            hashField(digest, config.deviceId());
            hashField(digest, userId);
            key = "vibe-account-" + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
        SqliteClientStorage existing = accountStores.get(key);
        if (existing != null) return existing;
        SqliteClientStorage opened = new SqliteClientStorage(config.storageDir(), key);
        accountStores.put(key, opened);
        return opened;
    }

    public synchronized CompletableFuture<Void> start() {
        if (!running.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(null);
        }

        try {
            transport.start();
        } catch (IOException e) {
            return CompletableFuture.failedFuture(e);
        }

        // Start heartbeat sender
        scheduler.scheduleWithFixedDelay(this::sendHeartbeat, config.heartbeatIntervalMs(), config.heartbeatIntervalMs(), TimeUnit.MILLISECONDS);

        return connect();
    }

    public CompletableFuture<Void> connect() {
        if (!running.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Client is closed"));
        }

        if (connection != null && connection.isOpen() && connectionState == ConnectionState.ESTABLISHED) {
            return CompletableFuture.completedFuture(null);
        }

        if (!connecting.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(null);
        }

        CompletableFuture<Void> connectFuture = new CompletableFuture<>();

        log.info("Connecting to {}:{} (TLS={})...", config.host(), config.port(), config.tlsEnabled());
        transport.connect(config.host(), config.port(), this::onFrameReceived, new ConnectionListener() {
            @Override
            public void onConnected(TransportConnection conn) {
                synchronized (VibeClient.this) {
                    if (!running.get()) {
                        conn.close();
                        connectFuture.completeExceptionally(new IOException("Client closed"));
                        return;
                    }
                    connection = conn;
                    negotiatedCapabilities = 0;
                    authenticatedConnection = null;
                    connecting.set(false);
                    reconnectAttempts = 0;
                    log.info("TCP connection established with server");
                    setConnectionState(ConnectionState.HANDSHAKING_PROTOCOL);
                    sendProtocolHandshake();
                    connectFuture.complete(null);
                }
            }

            @Override
            public void onStateChanged(TransportConnection conn, ConnectionState oldState, ConnectionState newState) {
                synchronized (VibeClient.this) {
                    if (connection == conn) setConnectionState(newState);
                }
            }

            @Override
            public void onClosed(TransportConnection conn, Throwable cause) {
                synchronized (VibeClient.this) {
                    if (connection != conn) return;
                    connection = null;
                    negotiatedCapabilities = 0;
                    selectedContentRequests.clear();
                    authenticatedConnection = null;
                    authenticationInFlight = false;
                    authGeneration++;
                    connecting.set(false);
                    setConnectionState(ConnectionState.CLOSED);
                    failPendingRequests(cause != null ? cause : new IOException("Connection closed"));
                    if (running.get()) scheduleReconnect();
                }
            }
        }).exceptionally(ex -> {
            connecting.set(false);
            connectFuture.completeExceptionally(ex);
            if (running.get()) {
                scheduleReconnect();
            }
            return null;
        });

        return connectFuture;
    }

    private void scheduleReconnect() {
        if (!running.get() || connecting.get()) {
            return;
        }

        reconnectAttempts++;
        long delay = (long) Math.min(
                config.reconnectInitialDelayMs() * Math.pow(config.reconnectBackoffMultiplier(), reconnectAttempts - 1),
                config.reconnectMaxDelayMs()
        );

        log.info("Scheduling reconnect attempt #{} in {}ms", reconnectAttempts, delay);
        scheduler.schedule(this::connect, delay, TimeUnit.MILLISECONDS);
    }

    private void sendProtocolHandshake() {
        if (connection == null || !connection.isOpen()) {
            return;
        }

        TransportConnection owner = connection;
        long cid = nextCorrelationId();
        int requested=HandshakeAckPayload.CAP_SELECTED_CONTENT_SNAPSHOT;
        HandshakePayload payload = new HandshakePayload(1, config.clientVersion(), config.deviceId(), requested);
        Frame frame = Frame.create(FrameType.HANDSHAKE, cid, payload.encode());
        sendRequest(frame, cid).whenComplete((ack, error) -> {
            synchronized (VibeClient.this) {
                if (connection!=owner) return;
                if (error!=null || ack.type()!=FrameType.HANDSHAKE_ACK) {
                    log.warn("Protocol handshake did not complete");
                    owner.close();
                    return;
                }
                try {
                    var accepted=HandshakeAckPayload.decode(ack.payload().duplicate());
                    if ((accepted.grantedCapabilities() & ~requested)!=0)
                        throw new IllegalArgumentException("Unrequested handshake capabilities");
                    negotiatedCapabilities=accepted.grantedCapabilities();
                } catch (RuntimeException malformed) {
                    log.warn("Invalid protocol handshake acknowledgement",malformed);
                    owner.close();
                    return;
                }
                log.info("Handshake ACK received from server");
                if (session!=null) resumeSession();
            }
        });
    }

    private synchronized void resumeSession() {
        LocalSession expected = session;
        TransportConnection owner = connection;
        long generation = authGeneration;
        if (expected == null || owner == null || expected.token() == null || authenticationInFlight) return;
        authenticationInFlight = true;

        long cid = nextCorrelationId();
        AuthenticatePayload payload = AuthenticatePayload.withToken(expected.username(), expected.token(), config.deviceId());
        Frame frame = Frame.create(FrameType.AUTHENTICATE, cid, payload.encode());
        sendRequest(frame, cid).whenComplete((res, error) -> {
            synchronized (VibeClient.this) {
                if (connection != owner || session != expected || authGeneration != generation) return;
                authenticationInFlight = false;
                if (error != null || res.type() != FrameType.AUTH_RESULT) {
                    owner.close();
                    return;
                }
                AuthResultPayload result = AuthResultPayload.decode(res.payload().duplicate());
                if (result.isSuccess() && expected.userId().equals(result.userId())) {
                    authenticatedConnection = owner;
                    setConnectionState(ConnectionState.ESTABLISHED);
                    log.info("Successfully resumed authenticated session for user {}", expected.userId());
                    resubscribeConversations(expected);
                    outboxProcessor.triggerDrain();
                } else {
                    log.warn("Session resume rejected or mismatched account");
                    session = null;
                    authenticatedConnection = null;
                    authGeneration++;
                    owner.close();
                }
            }
        });
    }

    private void resubscribeConversations(LocalSession expected) {
        try {
            List<StoredConversation> convs = expected.storage().getAllConversations();
            for (StoredConversation conv : convs) {
                SubscribePayload sub = new SubscribePayload(conv.conversationId(), conv.lastSeq(), 100);
                long cid = nextCorrelationId();
                sendFrameForSession(expected, Frame.create(FrameType.SUBSCRIBE, cid, sub.encode()));
            }
        } catch (Exception e) {
            log.warn("Error re-subscribing to conversations: {}", e.getMessage());
        }
    }

    private void sendHeartbeat() {
        if (connection != null && connection.isOpen()) {
            long cid = nextCorrelationId();
            HeartbeatPayload hb = HeartbeatPayload.ping();
            connection.send(Frame.create(FrameType.HEARTBEAT, cid, hb.encode()));
        }
    }

    // --- Authentication APIs ---

    public synchronized CompletableFuture<AuthResultPayload> register(
            String username,
            String password,
            String displayName,
            String bio,
            String avatarUrl
    ) {
        if (session != null || authenticationInFlight) {
            return CompletableFuture.failedFuture(new IllegalStateException("Log out before registering another account"));
        }
        long registrationGeneration = authGeneration;
        TransportConnection registrationConnection = connection;
        String clientMsgId = "reg-" + UUID.randomUUID();
        String userId = "u-" + UUID.randomUUID();
        RegisterUserCommand cmd = new RegisterUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                userId, config.deviceId(), clientMsgId, username,
                com.vibe.domain.auth.PasswordHasher.hashPassword(password),
                displayName, bio, avatarUrl
        );

        ByteBuffer encoded = cmd.encode();
        byte[] payloadBytes = new byte[encoded.remaining()];
        encoded.get(payloadBytes);

        CommandPayload cmdPayload = new CommandPayload(CommandType.REGISTER_USER, clientMsgId, null, payloadBytes);
        long cid = nextCorrelationId();
        Frame frame = Frame.create(FrameType.COMMAND, cid, cmdPayload.encode());

        return sendRequest(frame, cid).thenCompose(resFrame -> {
            if (resFrame.type() == FrameType.COMMAND_RESULT) {
                CommandResultPayload res = CommandResultPayload.decode(resFrame.payload().duplicate());
                if (res.isSuccess()) {
                    // A stale registration response cannot choose an account.
                    synchronized (VibeClient.this) {
                        if (connection != registrationConnection || authGeneration != registrationGeneration) {
                            return CompletableFuture.failedFuture(new IOException("Registration superseded"));
                        }
                        return login(username, password);
                    }
                } else {
                    String errorMsg = new String(res.payload(), StandardCharsets.UTF_8);
                    return CompletableFuture.completedFuture(AuthResultPayload.failure(res.errorCode(), errorMsg));
                }
            } else {
                return CompletableFuture.failedFuture(new IOException("Unexpected frame type: " + resFrame.type()));
            }
        });
    }

    public synchronized CompletableFuture<AuthResultPayload> login(String username, String password) {
        TransportConnection owner = connection;
        if (owner == null || !owner.isOpen()) {
            return CompletableFuture.failedFuture(new IOException("Not connected to server"));
        }
        if (authenticationInFlight) {
            return CompletableFuture.failedFuture(new IllegalStateException("Authentication already in progress"));
        }
        if (session != null && !session.username().equals(username)) {
            return CompletableFuture.failedFuture(new IllegalStateException("Log out and reconnect before switching accounts"));
        }
        // An explicit authentication attempt revokes previous online and
        // local-send authority until this exact connection proves identity.
        long generation = ++authGeneration;
        session = null;
        authenticatedConnection = null;
        authenticationInFlight = true;
        clearActiveDownloads(new IOException("Authentication changed"));
        long cid = nextCorrelationId();
        AuthenticatePayload payload = AuthenticatePayload.withPassword(username, password, config.deviceId());
        Frame frame = Frame.create(FrameType.AUTHENTICATE, cid, payload.encode());

        return sendRequest(frame, cid).thenApply(resFrame -> {
            synchronized (VibeClient.this) {
                if (connection != owner || generation != authGeneration) {
                    throw new CompletionException(new IOException("Authentication superseded"));
                }
                authenticationInFlight = false;
                if (resFrame.type() != FrameType.AUTH_RESULT) {
                    owner.close();
                    throw new IllegalStateException("Unexpected response to AUTH: " + resFrame.type());
                }
                AuthResultPayload result = AuthResultPayload.decode(resFrame.payload().duplicate());
                if (!result.isSuccess()) {
                    owner.close();
                    return result;
                }
                try {
                    if (result.userId() == null || result.userId().isEmpty()) {
                        throw new IOException("Missing authenticated user identity");
                    }
                    SqliteClientStorage storage = accountStorage(result.userId());
                    LocalSession accepted = new LocalSession(result.userId(), username, result.token(), storage);
                    session = accepted;
                    authenticatedConnection = owner;
                    setConnectionState(ConnectionState.ESTABLISHED);
                    log.info("User {} logged in successfully", username);
                    for (VibeClientListener l : listeners) {
                        l.onAuthenticated(result.userId(), result.token());
                    }
                    resubscribeConversations(accepted);
                    outboxProcessor.triggerDrain();
                } catch (SQLException | IOException error) {
                    session = null;
                    authenticatedConnection = null;
                    owner.close();
                    throw new CompletionException(error);
                }
                return result;
            }
        }).whenComplete((result, error) -> {
            if (error != null) {
                synchronized (VibeClient.this) {
                    if (connection == owner && authGeneration == generation) {
                        authenticationInFlight = false;
                        session = null;
                        authenticatedConnection = null;
                        owner.close();
                    }
                }
            }
        });
    }

    public CompletableFuture<Void> logout() {
        TransportConnection owner;
        synchronized (this) {
            authGeneration++;
            session = null;
            authenticatedConnection = null;
            authenticationInFlight = false;
            clearActiveDownloads(new IOException("Logged out"));
            owner = connection;
            connection = null;
            connecting.set(false);
            setConnectionState(ConnectionState.CLOSED);
            failPendingRequests(new IOException("Logged out"));
        }
        if (owner != null && owner.isOpen()) owner.close();
        if (running.get()) scheduleReconnect();
        return CompletableFuture.completedFuture(null);
    }

    // --- Messaging & Commands ---

    public CompletableFuture<CommandResultPayload> createConversation(
            ConversationType type,
            String title,
            List<String> memberUserIds
    ) {
        LocalSession active = requireOnlineSession();
        UUID convId = UUID.randomUUID();
        String clientMsgId = "c-" + UUID.randomUUID();
        List<String> allMembers = new ArrayList<>(memberUserIds);
        if (!allMembers.contains(active.userId())) {
            allMembers.add(active.userId());
        }

        CreateConversationCommand cmd = new CreateConversationCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                active.userId(), config.deviceId(), clientMsgId,
                convId, type, title, allMembers
        );

        ByteBuffer buf = cmd.encode();
        byte[] payloadBytes = new byte[buf.remaining()];
        buf.get(payloadBytes);

        CommandPayload cmdPayload = new CommandPayload(CommandType.CREATE_CONVERSATION, clientMsgId, convId, payloadBytes);
        long cid = nextCorrelationId();
        Frame frame = Frame.create(FrameType.COMMAND, cid, cmdPayload.encode());

        return sendForSession(active, frame, cid).thenApply(resFrame -> {
            CommandResultPayload result = CommandResultPayload.decode(resFrame.payload().duplicate());
            if (result.isSuccess()) {
                try {
                    active.storage().saveConversation(new StoredConversation(
                            convId, type, title, System.currentTimeMillis(), 0, 0
                    ));
                    // Subscribe to events
                    SubscribePayload sub = new SubscribePayload(convId, 0, 100);
                    sendFrameForSession(active, Frame.create(FrameType.SUBSCRIBE, nextCorrelationId(), sub.encode()));
                } catch (Exception e) {
                    log.warn("Failed to cache newly created conversation: {}", e.getMessage());
                }
            }
            return result;
        });
    }

    public CompletableFuture<CommandResultPayload> sendMessage(
            UUID conversationId,
            String content,
            AttachmentInfo attachment
    ) {
        return sendMessage(conversationId, content, attachment, null);
    }

    public CompletableFuture<CommandResultPayload> sendMessage(
            UUID conversationId,
            String content,
            AttachmentInfo attachment,
            UUID replyToMessageId
    ) {
        try {
            return submitMessage(conversationId, content, attachment, replyToMessageId).result();
        } catch (SQLException | RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    /** Receipt for the local durable transaction, distinct from the eventual server result. */
    public record MessageSubmission(UUID messageId, CompletableFuture<CommandResultPayload> result) {}

    public MessageSubmission submitMessage(UUID conversationId, String content,
                                           AttachmentInfo attachment, UUID replyToMessageId) throws SQLException {
        return submitMessage(conversationId, content, attachment, replyToMessageId, null);
    }

    /** An optional expected store binds a prepared draft to its original local account. */
    public MessageSubmission submitMessage(UUID conversationId, String content,
                                           AttachmentInfo attachment, UUID replyToMessageId,
                                           SqliteClientStorage expectedStorage) throws SQLException {
        LocalSession active = session;
        if (active == null || !running.get()) {
            throw new IllegalStateException("No verified local account");
        }
        if (expectedStorage != null && active.storage() != expectedStorage) {
            throw new IllegalStateException("Prepared draft belongs to a different local account");
        }
        UUID messageId = UUID.randomUUID();
        String clientMsgId = "m-" + UUID.randomUUID();
        long now = System.currentTimeMillis();

        SendMessageCommand cmd = new SendMessageCommand(
                UUID.randomUUID(), now,
                active.userId(), config.deviceId(), clientMsgId,
                messageId, conversationId, content, attachment, replyToMessageId
        );

        ByteBuffer buf = cmd.encode();
        byte[] payloadBytes = new byte[buf.remaining()];
        buf.get(payloadBytes);

        // A message is accepted locally only after its command and cache row
        // have committed together. Never publish an unrecorded command.
        OutboxItem item = new OutboxItem(
                clientMsgId, CommandType.SEND_MESSAGE, conversationId, payloadBytes, now, 0
        );
        // Register a possible online receipt before publishing the SQLite
        // transaction: the existing drainer may notice the new row as soon
        // as it commits, before this caller publishes its wake.
        var ticket = outboxProcessor.prepare(active, clientMsgId, messageId);
        try {
            active.storage().persistPendingMessage(new StoredMessage(
                    messageId, conversationId, cmd.callerUserId(), 0,
                    cmd.content(), now, MessageDeliveryStatus.PENDING_OUTBOX,
                    attachment != null ? attachment.attachmentId() : null,
                    attachment != null ? attachment.fileName() : null,
                    attachment != null ? attachment.sizeBytes() : 0
            ).withReplyIdentity(cmd.replyToMessageId()), item);
        } catch (SQLException | RuntimeException e) {
            outboxProcessor.discard(ticket, e);
            log.error("Failed to persist message to SQLite outbox: {}", e.getMessage(), e);
            throw e;
        }

        // The durable queue is the sole delivery path for both online and
        // offline messages. A blocked or disconnected session still gets a
        // local acceptance receipt; never publish ahead of an older head.
        outboxProcessor.accepted(active, ticket);
        return new MessageSubmission(messageId, ticket.result());
    }


    /**
     * Refresh one already committed message using the server's negotiated
     * selected-content capability. False means no authoritative snapshot
     * is available; it never means the cached message was deleted.
     * This query cannot advance or acknowledge a subscription cursor.
     */
    public synchronized CompletableFuture<Boolean> refreshMessageContent(UUID conversationId,UUID messageId) {
        LocalSession active=activeSession();
        TransportConnection owner=connection;
        long generation=authGeneration;
        if (active==null || owner==null || authenticatedConnection!=owner)
            return CompletableFuture.failedFuture(new IOException("No authenticated content session"));
        if ((negotiatedCapabilities & HandshakeAckPayload.CAP_SELECTED_CONTENT_SNAPSHOT)==0)
            return CompletableFuture.failedFuture(new UnsupportedOperationException("Selected content snapshots not negotiated"));
        try {
            if (conversationId==null || messageId==null || !active.storage().knowsContentParent(conversationId,messageId))
                return CompletableFuture.failedFuture(new IOException("Message has no verified local send and reply identity"));
        } catch (SQLException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        long cid=nextCorrelationId();
        var request=new ContentSnapshotRequestPayload(conversationId,messageId);
        selectedContentRequests.add(cid);
        return sendForSession(active,Frame.create(FrameType.CONTENT_SNAPSHOT_REQUEST,cid,request.encode()),cid)
                .thenApply(response -> {
                    synchronized (VibeClient.this) {
                        if (connection!=owner || activeSession()!=active || authGeneration!=generation ||
                                authenticatedConnection!=owner)
                            throw new CompletionException(new IOException("Content snapshot session changed"));
                        if (response.type()==FrameType.ERROR) {
                            var error=ErrorPayload.decode(response.payload().duplicate());
                            if (error.resolveErrorCode()==com.vibe.protocol.ErrorCode.DOMAIN_MESSAGE_NOT_FOUND)
                                return false;
                            throw new CompletionException(new IOException("Selected content rejected: "+error.resolveErrorCode()));
                        }
                        if (response.type()!=FrameType.CONTENT_SNAPSHOT_RESULT)
                            throw new CompletionException(new IOException("Unexpected content snapshot response"));
                        try {
                            var snapshot=ContentSnapshotPayload.decode(response.payload().duplicate());
                            if (!snapshot.conversationId().equals(conversationId) || !snapshot.messageId().equals(messageId))
                                throw new IOException("Content snapshot response identity mismatch");
                            active.storage().acceptContentSnapshot(snapshot);
                            return true;
                        } catch (SQLException | IOException | RuntimeException problem) {
                            throw new CompletionException(problem);
                        }
                    }
                }).whenComplete((result,failure) -> selectedContentRequests.remove(cid));
    }

    public CompletableFuture<CommandResultPayload> addReaction(UUID conversationId, UUID messageId, String emoji) {
        LocalSession active = requireOnlineSession();
        String clientMsgId = "r-" + UUID.randomUUID();
        AddReactionCommand cmd = new AddReactionCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                active.userId(), config.deviceId(), clientMsgId,
                conversationId, messageId, emoji
        );

        ByteBuffer buf = cmd.encode();
        byte[] payloadBytes = new byte[buf.remaining()];
        buf.get(payloadBytes);

        CommandPayload cmdPayload = new CommandPayload(CommandType.ADD_REACTION, clientMsgId, conversationId, payloadBytes);
        long cid = nextCorrelationId();
        Frame frame = Frame.create(FrameType.COMMAND, cid, cmdPayload.encode());

        return sendForSession(active, frame, cid).thenApply(resFrame ->
                CommandResultPayload.decode(resFrame.payload().duplicate())
        );
    }

    public synchronized CompletableFuture<Void> sendReadReceipt(UUID conversationId, long readSeq) {
        if (!isAuthenticated()) {
            return CompletableFuture.completedFuture(null);
        }
        AcknowledgePayload ack = AcknowledgePayload.read(conversationId, readSeq);
        long cid = nextCorrelationId();
        connection.send(Frame.create(FrameType.ACKNOWLEDGE, cid, ack.encode()));
        return CompletableFuture.completedFuture(null);
    }

    public synchronized CompletableFuture<Void> sendTyping(UUID conversationId, boolean typing) {
        if (!isAuthenticated()) {
            return CompletableFuture.completedFuture(null);
        }
        CancelPayload cancel = new CancelPayload(nextCorrelationId(), typing ? "typing_start" : "typing_stop");
        connection.send(Frame.create(FrameType.CANCEL, nextCorrelationId(), cancel.encode()));
        return CompletableFuture.completedFuture(null);
    }

    public CompletableFuture<CommandResultPayload> addFriend(String targetUserId) {
        LocalSession active = requireOnlineSession();
        String clientMsgId = "f-" + UUID.randomUUID();
        FriendUserCommand cmd = new FriendUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                active.userId(), config.deviceId(), clientMsgId, targetUserId
        );

        ByteBuffer buf = cmd.encode();
        byte[] payloadBytes = new byte[buf.remaining()];
        buf.get(payloadBytes);

        CommandPayload cmdPayload = new CommandPayload(CommandType.FRIEND_USER, clientMsgId, null, payloadBytes);
        long cid = nextCorrelationId();
        Frame frame = Frame.create(FrameType.COMMAND, cid, cmdPayload.encode());

        return sendForSession(active, frame, cid).thenApply(resFrame ->
                CommandResultPayload.decode(resFrame.payload().duplicate())
        );
    }

    public CompletableFuture<CommandResultPayload> blockUser(String targetUserId) {
        LocalSession active = requireOnlineSession();
        String clientMsgId = "b-" + UUID.randomUUID();
        BlockUserCommand cmd = new BlockUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(),
                active.userId(), config.deviceId(), clientMsgId, targetUserId
        );

        ByteBuffer buf = cmd.encode();
        byte[] payloadBytes = new byte[buf.remaining()];
        buf.get(payloadBytes);

        CommandPayload cmdPayload = new CommandPayload(CommandType.BLOCK_USER, clientMsgId, null, payloadBytes);
        long cid = nextCorrelationId();
        Frame frame = Frame.create(FrameType.COMMAND, cid, cmdPayload.encode());

        return sendForSession(active, frame, cid).thenApply(resFrame ->
                CommandResultPayload.decode(resFrame.payload().duplicate())
        );
    }

    // --- Attachment Pipeline ---

    public CompletableFuture<AttachmentInfo> uploadAttachment(
            Path filePath,
            String mimeType,
            AttachmentProgressListener progressListener
    ) {
        LocalSession active = requireOnlineSession();
        return CompletableFuture.supplyAsync(() -> {
            try {
                if (!Files.exists(filePath)) {
                    throw new IOException("File does not exist: " + filePath);
                }

                long totalBytes = Files.size(filePath);
                String filename = filePath.getFileName().toString();
                UUID attachmentId = UUID.randomUUID();

                CRC32C overallCrc = new CRC32C();
                byte[] buffer = new byte[ATTACHMENT_CHUNK_SIZE];
                int totalChunks = (int) Math.ceil((double) totalBytes / ATTACHMENT_CHUNK_SIZE);
                if (totalChunks == 0) totalChunks = 1;

                long bytesSent = 0;
                try (InputStream in = Files.newInputStream(filePath)) {
                    int chunkIndex = 0;
                    int bytesRead;
                    while ((bytesRead = in.read(buffer)) != -1) {
                        byte[] chunkData = new byte[bytesRead];
                        System.arraycopy(buffer, 0, chunkData, 0, bytesRead);
                        overallCrc.update(chunkData, 0, bytesRead);

                        CRC32C chunkCrc = new CRC32C();
                        chunkCrc.update(chunkData, 0, bytesRead);

                        AttachmentChunkPayload payload = new AttachmentChunkPayload(
                                attachmentId, chunkIndex, totalChunks, (int) chunkCrc.getValue(), chunkData
                        );

                        long cid = nextCorrelationId();
                        Frame frame = Frame.create(FrameType.ATTACHMENT_CHUNK, cid, payload.encode());
                        if (!sendFrameForSession(active, frame)) {
                            throw new IOException("Attachment session changed");
                        }

                        bytesSent += bytesRead;
                        chunkIndex++;

                        if (progressListener != null) {
                            double percent = (double) bytesSent / totalBytes * 100.0;
                            progressListener.onProgress(attachmentId, bytesSent, totalBytes, percent);
                        }
                    }
                }

                if (progressListener != null) {
                    progressListener.onComplete(attachmentId);
                }

                return new AttachmentInfo(attachmentId, filename, mimeType, totalBytes, (int) overallCrc.getValue(), true);
            } catch (Exception e) {
                if (progressListener != null) {
                    progressListener.onError(null, e);
                }
                throw new CompletionException(e);
            }
        });
    }

    public CompletableFuture<Path> downloadAttachment(
            UUID attachmentId,
            Path destinationFile,
            AttachmentProgressListener progressListener
    ) {
        LocalSession active = requireOnlineSession();
        CompletableFuture<Path> future = new CompletableFuture<>();
        activeDownloads.put(attachmentId, future);
        if (progressListener != null) {
            downloadListeners.put(attachmentId, progressListener);
        }
        downloadBytesReceived.put(attachmentId, 0L);

        long cid = nextCorrelationId();
        AttachmentChunkPayload reqPayload = new AttachmentChunkPayload(attachmentId, 0, 0, 0, new byte[0]);
        Frame frame = Frame.create(FrameType.ATTACHMENT_CHUNK, cid, reqPayload.encode());
        if (!sendFrameForSession(active, frame)) {
            activeDownloads.remove(attachmentId);
            downloadListeners.remove(attachmentId);
            downloadBytesReceived.remove(attachmentId);
            future.completeExceptionally(new IOException("Attachment session changed"));
        }
        return future;
    }

    // --- Internal Frame Dispatcher ---

    private synchronized void onFrameReceived(TransportConnection conn, Frame frame) {
        if (connection != conn) return;
        boolean selectedContent = selectedContentRequests.remove(frame.correlationId());
        CompletableFuture<Frame> pending = pendingRequests.remove(frame.correlationId());
        if (pending != null) {
            pending.complete(frame);
        }

        switch (frame.type()) {
            case CONVERSATION_EVENT -> {
                LocalSession active = activeSession();
                if (active != null) handleConversationEvent(frame, active);
            }
            case ATTACHMENT_CHUNK -> {
                LocalSession active = activeSession();
                if (active != null) handleAttachmentChunk(frame, active);
            }
            case HEARTBEAT -> log.trace("Received server heartbeat");
            case ERROR -> {
                if (selectedContent && pending != null) break;
                ErrorPayload err = ErrorPayload.decode(frame.payload().duplicate());
                log.warn("Server sent error frame: {} - {}", err.errorCode(), err.message());
                for (VibeClientListener l : listeners) {
                    l.onError(err.resolveErrorCode().name(), err.message());
                }
            }
            default -> log.trace("Received frame of type {}", frame.type());
        }
    }

    private void handleConversationEvent(Frame frame, LocalSession active) {
        final ConversationEventPayload event;
        try {
            ByteBuffer envelope = frame.payload().duplicate();
            event = ConversationEventPayload.decode(envelope);
            if (envelope.hasRemaining()) throw new IOException("Unexpected conversation event suffix");
            if (event.eventType() == ConversationEventPayload.EVENT_MESSAGE_SENT) {
                ByteBuffer body = ByteBuffer.wrap(event.payload());
                MessageSentEvent mse = MessageSentEvent.decode(
                        event.eventId(), event.conversationId(), event.seqNumber(),
                        event.senderUserId(), event.timestamp(), body
                );
                if (body.hasRemaining()) throw new IOException("Unnegotiated message event suffix");
                // Canonical payload validation also rejects invalid flag bytes.
                // Old servers may omit the final absent-reply flag.
                ByteBuffer canonical = mse.encodePayload();
                ByteBuffer original = ByteBuffer.wrap(event.payload());
                if (mse.replyToMessageId() == null && canonical.remaining() == original.remaining()+1) {
                    canonical.limit(canonical.limit()-1);
                }
                if (!canonical.equals(original)) throw new IOException("Malformed message event body");
                UUID attId = mse.attachment() != null ? mse.attachment().attachmentId() : null;
                String attName = mse.attachment() != null ? mse.attachment().fileName() : null;
                long attSize = mse.attachment() != null ? mse.attachment().sizeBytes() : 0L;

                active.storage().acceptIncomingMessage(new StoredMessage(
                        mse.messageId(), event.conversationId(), event.senderUserId(),
                        event.seqNumber(), mse.content(), event.timestamp(), MessageDeliveryStatus.DELIVERED,
                        attId, attName, attSize
                ).withReplyIdentity(mse.replyToMessageId()));
            } else if (event.eventType() == ConversationEventPayload.EVENT_MESSAGE_EDITED) {
                ByteBuffer body = ByteBuffer.wrap(event.payload());
                var edit = MessageEditedEvent.decode(event.eventId(),event.conversationId(),event.seqNumber(),
                        event.senderUserId(),event.timestamp(),body);
                if (body.hasRemaining() || !edit.encodePayload().equals(ByteBuffer.wrap(event.payload())))
                    throw new IOException("Malformed message edit event");
                active.storage().acceptIncomingMutation(event.conversationId(),edit.messageId(),
                        event.seqNumber(),event.eventId(),event.senderUserId(),event.timestamp(),false,edit.newContent());
            } else if (event.eventType() == ConversationEventPayload.EVENT_MESSAGE_DELETED) {
                ByteBuffer body = ByteBuffer.wrap(event.payload());
                var deletion = MessageDeletedEvent.decode(event.eventId(),event.conversationId(),event.seqNumber(),
                        event.senderUserId(),event.timestamp(),body);
                if (body.hasRemaining() || !deletion.encodePayload().equals(ByteBuffer.wrap(event.payload())))
                    throw new IOException("Malformed message delete event");
                active.storage().acceptIncomingMutation(event.conversationId(),deletion.messageId(),
                        event.seqNumber(),event.eventId(),event.senderUserId(),event.timestamp(),true,"");
            }
        } catch (Exception failure) {
            // A later event must not advance the cumulative cursor past a
            // failed local write. Invalidate this delivery epoch before closing
            // the socket. Reauthentication resubscribes from committed storage.
            log.warn("Conversation event not locally committed; reconnecting: {}", failure.getMessage());
            TransportConnection owner = authenticatedConnection;
            if (activeSession() == active && connection == owner && owner != null) {
                authenticatedConnection = null;
                owner.close();
            }
            return;
        }

        AcknowledgePayload ack = AcknowledgePayload.delivered(event.conversationId(), event.seqNumber());
        sendFrameForSession(active, Frame.create(FrameType.ACKNOWLEDGE, nextCorrelationId(), ack.encode()));
        for (VibeClientListener listener : listeners) {
            try {
                listener.onMessageReceived(event);
            } catch (RuntimeException failure) {
                log.warn("Conversation event listener failed after acceptance", failure);
            }
        }
    }

    private void handleAttachmentChunk(Frame frame, LocalSession active) {
        try {
            AttachmentChunkPayload chunk = AttachmentChunkPayload.decode(frame.payload().duplicate());
            UUID attId = chunk.attachmentId();
            CompletableFuture<Path> future = activeDownloads.get(attId);
            if (future == null) {
                return;
            }

            Path accountDir = active.storage().databasePath().resolveSibling(
                    active.storage().databasePath().getFileName() + ".attachments");
            Files.createDirectories(accountDir);
            Path tempTarget = accountDir.resolve("att-" + attId + ".tmp");

            try (FileChannel fc = FileChannel.open(tempTarget,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                long offset = (long) chunk.chunkIndex() * ATTACHMENT_CHUNK_SIZE;
                fc.write(ByteBuffer.wrap(chunk.chunkData()), offset);
            }

            long totalBytes = downloadBytesReceived.compute(attId, (k, current) -> (current != null ? current : 0L) + chunk.chunkData().length);
            AttachmentProgressListener l = downloadListeners.get(attId);
            if (l != null) {
                double percent = chunk.totalChunks() > 0 ? (double) (chunk.chunkIndex() + 1) / chunk.totalChunks() * 100.0 : 100.0;
                l.onProgress(attId, totalBytes, 0, percent);
            }

            if (chunk.chunkIndex() >= chunk.totalChunks() - 1) {
                Path finalPath = accountDir.resolve("att-" + attId + ".bin");
                Files.move(tempTarget, finalPath);
                if (l != null) {
                    l.onComplete(attId);
                }
                activeDownloads.remove(attId);
                downloadListeners.remove(attId);
                downloadBytesReceived.remove(attId);
                future.complete(finalPath);
            }
        } catch (Exception e) {
            log.error("Failed to handle attachment chunk: {}", e.getMessage(), e);
        }
    }

    void resolveOutboxResult(LocalSession expected, OutboxItem item, CommandResultPayload result)
            throws SQLException {
        if (!expected.storage().settleQueuedMessage(item, result)) return;
        // Do not invoke application code on the ordered delivery worker:
        // a listener may submit a new message and await its receipt.
        if (session != expected) return;
        List<VibeClientListener> recipients = List.copyOf(listeners);
        if (recipients.isEmpty()) return;
        try {
            settlementNotifications.execute(() -> {
                for (VibeClientListener listener : recipients) {
                    // A late receipt may settle its original database, but
                    // cannot notify a different account or superseding session.
                    if (session != expected) return;
                    if (!listeners.contains(listener)) continue;
                    try {
                        listener.onOutboxSettled(this, expected.userId(), item.conversationId());
                    } catch (RuntimeException error) {
                        log.warn("Listener failed after local outbox commit", error);
                    }
                }
            });
        } catch (RejectedExecutionException closed) {
            // Closing the client discards pending notifications, not the
            // successful SQLite transaction or its authoritative result.
            if (session == expected) log.warn("Outbox notification executor unavailable", closed);
        }
    }

    synchronized LocalSession activeSession() {
        return isAuthenticated() ? session : null;
    }

    synchronized DeliveryEpoch activeDeliveryEpoch() {
        LocalSession active = activeSession();
        return active == null ? null : new DeliveryEpoch(active, authGeneration);
    }

    synchronized CompletableFuture<Frame> sendForDeliveryEpoch(DeliveryEpoch expected, Frame frame, long cid) {
        if (expected == null || !expected.equals(activeDeliveryEpoch())) {
            return CompletableFuture.failedFuture(new IOException("Authenticated delivery epoch changed"));
        }
        return sendRequest(frame, cid);
    }

    synchronized CompletableFuture<Frame> sendForSession(LocalSession expected, Frame frame, long cid) {
        if (expected == null || activeSession() != expected) {
            return CompletableFuture.failedFuture(new IOException("Authenticated session changed"));
        }
        return sendRequest(frame, cid);
    }

    private synchronized boolean sendFrameForSession(LocalSession expected, Frame frame) {
        if (expected == null || activeSession() != expected) return false;
        return connection.send(frame);
    }

    public synchronized CompletableFuture<Frame> sendRequest(Frame frame, long correlationId) {
        CompletableFuture<Frame> future = new CompletableFuture<>();
        if (connection == null || !connection.isOpen()) {
            future.completeExceptionally(new IOException("Not connected to server"));
            return future;
        }

        pendingRequests.put(correlationId, future);

        // Schedule timeout
        scheduler.schedule(() -> {
            CompletableFuture<Frame> timedOut = pendingRequests.remove(correlationId);
            if (timedOut != null) {
                timedOut.completeExceptionally(new TimeoutException("Request " + correlationId + " timed out"));
            }
        }, config.ackTimeoutMs(), TimeUnit.MILLISECONDS);

        if (!connection.send(frame)) {
            pendingRequests.remove(correlationId, future);
            future.completeExceptionally(new IOException("Transport rejected frame"));
        }
        return future;
    }

    private void clearActiveDownloads(Throwable cause) {
        for (CompletableFuture<Path> download : activeDownloads.values()) {
            download.completeExceptionally(cause);
        }
        activeDownloads.clear();
        downloadListeners.clear();
        downloadBytesReceived.clear();
    }

    public long nextCorrelationId() {
        return correlationSeq.getAndIncrement();
    }

    private void failPendingRequests(Throwable cause) {
        for (Map.Entry<Long, CompletableFuture<Frame>> entry : pendingRequests.entrySet()) {
            entry.getValue().completeExceptionally(cause);
        }
        pendingRequests.clear();
    }

    private void setConnectionState(ConnectionState state) {
        this.connectionState = state;
        for (VibeClientListener l : listeners) {
            try {
                l.onConnectionStateChanged(state);
            } catch (Exception e) {
                log.warn("Error in listener onConnectionStateChanged: {}", e.getMessage());
            }
        }
    }

    private LocalSession requireOnlineSession() {
        LocalSession active = activeSession();
        if (active == null) {
            throw new IllegalStateException("Client must be authenticated before performing this action");
        }
        return active;
    }

    public boolean isConnected() {
        return connection != null && connection.isOpen();
    }

    public boolean isAuthenticated() {
        TransportConnection owner = connection;
        return session != null && owner != null && owner == authenticatedConnection &&
                owner.isOpen() && connectionState == ConnectionState.ESTABLISHED;
    }

    public String authenticatedUserId() {
        LocalSession active = session;
        return active == null ? null : active.userId();
    }

    public String authenticatedUsername() {
        LocalSession active = session;
        return active == null ? null : active.username();
    }

    public SqliteClientStorage storage() {
        LocalSession active = session;
        if (active == null) throw new IllegalStateException("No verified local account");
        return active.storage();
    }

    public VibeClientConfig config() {
        return config;
    }

    public void addListener(VibeClientListener listener) {
        listeners.add(listener);
    }

    public void removeListener(VibeClientListener listener) {
        listeners.remove(listener);
    }

    @Override
    public void close() {
        TransportConnection owner;
        List<SqliteClientStorage> stores;
        synchronized (this) {
            if (!running.compareAndSet(true, false)) return;
            authGeneration++;
            session = null;
            authenticatedConnection = null;
            authenticationInFlight = false;
            clearActiveDownloads(new IOException("Client closed"));
            owner = connection;
            connection = null;
            stores = new ArrayList<>(accountStores.values());
            accountStores.clear();
        }
        // Do not hold the session monitor while stopping transport workers.
        scheduler.shutdownNow();
        outboxProcessor.close();
        settlementNotifications.shutdownNow();
        if (owner != null) owner.close();
        transport.close();
        for (SqliteClientStorage storage : stores) {
            try {
                storage.close();
            } catch (SQLException e) {
                log.warn("Error closing SQLite storage: {}", e.getMessage());
            }
        }
        failPendingRequests(new IOException("Client closed"));
        log.info("VibeClient shut down cleanly");
    }
}
