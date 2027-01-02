package com.vibe.sdk.storage;

import com.vibe.domain.command.DomainCommandCodec;
import com.vibe.domain.command.SendMessageCommand;
import com.vibe.domain.entity.ConversationType;
import com.vibe.protocol.payload.CommandType;
import com.vibe.protocol.payload.CommandResultPayload;
import com.vibe.protocol.payload.ContentSnapshotPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * SQLite-backed local cache and durable outbox for the Vibe Client SDK.
 */
public final class SqliteClientStorage implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SqliteClientStorage.class);

    private final Path dbPath;
    private final Connection connection;

    public SqliteClientStorage(Path storageDir, String databaseName) throws SQLException, IOException {
        Files.createDirectories(storageDir);
        this.dbPath = storageDir.resolve(databaseName + ".db");
        String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
        this.connection = DriverManager.getConnection(url);

        try (Statement stmt = connection.createStatement()) {
            stmt.execute("PRAGMA journal_mode=WAL;");
            stmt.execute("PRAGMA synchronous=NORMAL;");
            stmt.execute("PRAGMA foreign_keys=ON;");
        }

        try {
            initSchema();
        } catch (SQLException failure) {
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
        log.info("Initialized SQLite client storage at {}", dbPath);
    }

    public Path databasePath() {
        return dbPath;
    }

    private void initSchema() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS conversations (
                    conversation_id TEXT PRIMARY KEY,
                    type TEXT NOT NULL,
                    title TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    last_seq INTEGER NOT NULL DEFAULT 0,
                    unread_count INTEGER NOT NULL DEFAULT 0
                );
            """);

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS messages (
                    message_id TEXT PRIMARY KEY,
                    conversation_id TEXT NOT NULL,
                    sender_id TEXT NOT NULL,
                    seq_number INTEGER NOT NULL,
                    content TEXT NOT NULL,
                    timestamp INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    attachment_id TEXT,
                    attachment_name TEXT,
                    attachment_size INTEGER,
                    reply_to_message_id TEXT,
                    reply_identity_known INTEGER NOT NULL DEFAULT 0 CHECK(reply_identity_known IN (0,1)),
                    FOREIGN KEY (conversation_id) REFERENCES conversations(conversation_id) ON DELETE CASCADE
                );
            """);

            stmt.execute("""
                CREATE INDEX IF NOT EXISTS idx_messages_conv_seq
                ON messages(conversation_id, seq_number);
            """);


            // Keep immutable send rows for exact delayed outbox receipt checks.
            // Presentation mutations have their own authoritative sequence.
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS message_presentation (
                    message_id TEXT PRIMARY KEY,
                    mutation_seq INTEGER NOT NULL CHECK (mutation_seq > 0),
                    event_id TEXT NOT NULL,
                    actor_id TEXT NOT NULL,
                    mutated_at INTEGER NOT NULL,
                    deleted INTEGER NOT NULL CHECK (deleted IN (0, 1)),
                    content TEXT NOT NULL,
                    FOREIGN KEY (message_id) REFERENCES messages(message_id) ON DELETE CASCADE
                );
            """);

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS outbox (
                    client_message_id TEXT PRIMARY KEY,
                    command_type TEXT NOT NULL,
                    conversation_id TEXT,
                    payload BLOB NOT NULL,
                    created_at INTEGER NOT NULL,
                    retry_count INTEGER NOT NULL DEFAULT 0
                );
            """);

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS contacts (
                    user_id TEXT PRIMARY KEY,
                    username TEXT NOT NULL UNIQUE,
                    display_name TEXT NOT NULL,
                    bio TEXT,
                    avatar_url TEXT,
                    is_friend INTEGER NOT NULL DEFAULT 0,
                    is_blocked INTEGER NOT NULL DEFAULT 0
                );
            """);

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS sync_state (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );
            """);
        }
        ensureReplyIdentityColumns();
        initOutboxOrder();
    }

    // Pre-upgrade rows are explicitly unknown, not fabricated as no-reply.
    private void ensureReplyIdentityColumns() throws SQLException {
        transaction(() -> {
            boolean hasId=false, hasKnown=false;
            try (Statement stmt=connection.createStatement(); ResultSet rows=stmt.executeQuery("PRAGMA table_info(messages)")) {
                while (rows.next()) {
                    String name=rows.getString("name");
                    hasId |= name.equals("reply_to_message_id");
                    hasKnown |= name.equals("reply_identity_known");
                }
            }
            try (Statement stmt=connection.createStatement()) {
                if (!hasId) stmt.execute("ALTER TABLE messages ADD COLUMN reply_to_message_id TEXT");
                if (!hasKnown) stmt.execute("ALTER TABLE messages ADD COLUMN reply_identity_known INTEGER NOT NULL DEFAULT 0 CHECK(reply_identity_known IN (0,1))");
            }
        });
    }

    // Preserve the previous timestamp/rowid order for legacy records. New
    // durable acceptances receive immutable sequence numbers in the same
    // SQLite statement as the outbox insert, independent of wall-clock time.
    private void initOutboxOrder() throws SQLException {
        transaction(() -> {
            try (Statement stmt = connection.createStatement()) {
                boolean legacy;
                try (ResultSet rs = stmt.executeQuery("""
                        SELECT 1 FROM sqlite_master
                        WHERE type = 'table' AND name = 'outbox_enqueue_order'
                        """)) {
                    legacy = !rs.next();
                }
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS outbox_enqueue_order (
                        enqueue_seq INTEGER PRIMARY KEY AUTOINCREMENT,
                        client_message_id TEXT NOT NULL UNIQUE,
                        FOREIGN KEY (client_message_id) REFERENCES outbox(client_message_id) ON DELETE CASCADE
                    );
                    """);
                if (legacy) {
                    stmt.execute("""
                        INSERT INTO outbox_enqueue_order (client_message_id)
                        SELECT client_message_id FROM outbox
                        ORDER BY created_at ASC, rowid ASC;
                        """);
                } else {
                    // An established queue with missing order metadata is
                    // not a legacy queue. Do not guess where that item belongs.
                    try (ResultSet rs = stmt.executeQuery("""
                            SELECT 1 FROM outbox o LEFT JOIN outbox_enqueue_order q
                            ON q.client_message_id = o.client_message_id
                            WHERE q.client_message_id IS NULL LIMIT 1
                            """)) {
                        if (rs.next()) throw new SQLException("Outbox command has no durable enqueue order");
                    }
                }
                stmt.execute("""
                    CREATE TRIGGER IF NOT EXISTS outbox_record_enqueue_order
                    AFTER INSERT ON outbox
                    BEGIN
                        INSERT INTO outbox_enqueue_order (client_message_id) VALUES (NEW.client_message_id);
                    END;
                    """);
            }
        });
    }

    // --- Conversations ---

    public synchronized void saveConversation(StoredConversation conv) throws SQLException {
        String sql = """
            INSERT INTO conversations (conversation_id, type, title, created_at, last_seq, unread_count)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(conversation_id) DO UPDATE SET
                title = excluded.title,
                last_seq = MAX(conversations.last_seq, excluded.last_seq),
                unread_count = excluded.unread_count;
        """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, conv.conversationId().toString());
            ps.setString(2, conv.type().name());
            ps.setString(3, conv.title());
            ps.setLong(4, conv.createdAt());
            ps.setLong(5, conv.lastSeq());
            ps.setInt(6, conv.unreadCount());
            ps.executeUpdate();
        }
    }

    public synchronized Optional<StoredConversation> getConversation(UUID convId) throws SQLException {
        String sql = "SELECT * FROM conversations WHERE conversation_id = ?;";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, convId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapConversation(rs));
                }
            }
        }
        return Optional.empty();
    }

    public synchronized List<StoredConversation> getAllConversations() throws SQLException {
        List<StoredConversation> list = new ArrayList<>();
        String sql = "SELECT * FROM conversations ORDER BY last_seq DESC;";
        try (PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(mapConversation(rs));
            }
        }
        return list;
    }

    public synchronized void updateConversationLastSeq(UUID convId, long lastSeq) throws SQLException {
        String sql = "UPDATE conversations SET last_seq = MAX(last_seq, ?) WHERE conversation_id = ?;";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, lastSeq);
            ps.setString(2, convId.toString());
            ps.executeUpdate();
        }
    }

    // --- Messages ---

    public synchronized void saveMessage(StoredMessage msg) throws SQLException {
        String sql = """
            INSERT INTO messages (
                message_id, conversation_id, sender_id, seq_number, content,
                timestamp, status, attachment_id, attachment_name, attachment_size,
                reply_to_message_id, reply_identity_known
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(message_id) DO UPDATE SET
                seq_number = MAX(messages.seq_number, excluded.seq_number),
                status = excluded.status,
                reply_to_message_id = CASE WHEN excluded.reply_identity_known=1
                    THEN excluded.reply_to_message_id ELSE messages.reply_to_message_id END,
                reply_identity_known = MAX(messages.reply_identity_known, excluded.reply_identity_known)
            WHERE messages.reply_identity_known=0 OR excluded.reply_identity_known=0
                OR messages.reply_to_message_id IS excluded.reply_to_message_id;
        """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, msg.messageId().toString());
            ps.setString(2, msg.conversationId().toString());
            ps.setString(3, msg.senderId());
            ps.setLong(4, msg.seqNumber());
            ps.setString(5, msg.content());
            ps.setLong(6, msg.timestamp());
            ps.setString(7, msg.status().name());
            ps.setString(8, msg.attachmentId() != null ? msg.attachmentId().toString() : null);
            ps.setString(9, msg.attachmentName());
            ps.setLong(10, msg.attachmentSize());
            ps.setString(11,msg.replyToMessageId()==null?null:msg.replyToMessageId().toString());
            ps.setInt(12,msg.replyIdentityKnown()?1:0);
            if (ps.executeUpdate()!=1) throw new SQLException("Conflicting authoritative reply identity");
        }
    }

    /**
     * Persist an authoritative send and its replay frontier together.
     * A cached UUID cannot be reassigned to another conversation, sender,
     * payload, or committed sequence. Delivery events cannot regress READ.
     */
    public synchronized void acceptIncomingMessage(StoredMessage incoming) throws SQLException {
        if (incoming.seqNumber() <= 0 || incoming.status() != MessageDeliveryStatus.DELIVERED) {
            throw new SQLException("Invalid authoritative message event");
        }
        transaction(() -> {
            if (getConversation(incoming.conversationId()).isEmpty()) {
                throw new SQLException("Cannot receive into an unknown conversation");
            }
            var existing = messageById(incoming.messageId());
            if (existing.isPresent()) {
                StoredMessage prior = existing.get();
                if (!prior.conversationId().equals(incoming.conversationId()) ||
                        !Objects.equals(prior.senderId(), incoming.senderId()) ||
                        !Objects.equals(prior.content(), incoming.content()) ||
                        !Objects.equals(prior.attachmentId(), incoming.attachmentId()) ||
                        !Objects.equals(prior.attachmentName(), incoming.attachmentName()) ||
                        prior.attachmentSize() != incoming.attachmentSize() ||
                        (prior.seqNumber() != 0 && prior.seqNumber() != incoming.seqNumber()) ||
                        (prior.replyIdentityKnown() && incoming.replyIdentityKnown() &&
                         !Objects.equals(prior.replyToMessageId(),incoming.replyToMessageId()))) {
                    throw new SQLException("Incoming message conflicts with cached identity");
                }
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT 1 FROM messages WHERE conversation_id = ? AND seq_number = ? AND message_id <> ? LIMIT 1")) {
                ps.setString(1, incoming.conversationId().toString());
                ps.setLong(2, incoming.seqNumber());
                ps.setString(3, incoming.messageId().toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) throw new SQLException("Incoming message conflicts with committed sequence");
                }
            }
            // saveMessage preserves the tentative row's original timestamp
            // and immutable payload. The delivery state may only advance.
            if (existing.isEmpty() || existing.get().status() != MessageDeliveryStatus.READ ||
                    existing.get().seqNumber() == 0 ||
                    (!existing.get().replyIdentityKnown() && incoming.replyIdentityKnown())) {
                saveMessage(incoming);
                if (existing.isPresent() && existing.get().status() == MessageDeliveryStatus.READ) {
                    updateMessageStatus(incoming.messageId(), MessageDeliveryStatus.READ);
                }
            }
            updateConversationLastSeq(incoming.conversationId(), incoming.seqNumber());
        });
    }


    /**
     * Apply a live authoritative edit or deletion of a known committed send.
     * The rendered content and cumulative delivery frontier commit together.
     * The original send content and attachment remain available for delayed
     * receipt verification; this is presentation deletion, not secure erasure.
     */
    public synchronized void acceptIncomingMutation(UUID conversationId, UUID messageId,
            long mutationSeq, UUID eventId, String actorId, long timestamp,
            boolean deleted, String content) throws SQLException {
        if (conversationId == null || messageId == null || eventId == null ||
                actorId == null || actorId.isBlank() || content == null ||
                (deleted && !content.isEmpty()) || mutationSeq <= 0) {
            throw new SQLException("Invalid authoritative message mutation");
        }
        transaction(() -> {
            StoredMessage original = requireMutationParent(conversationId,messageId,mutationSeq,actorId,deleted);
            applyPresentationMutation(original,mutationSeq,eventId.toString(),actorId,timestamp,deleted,content,true);
        });
    }

    /** Known committed send with an authoritative reply envelope. Legacy rows
     * without recorded reply identity cannot be silently certified. */
    public synchronized boolean knowsContentParent(UUID conversation,UUID parent) throws SQLException {
        return messageById(parent).filter(row -> row.conversationId().equals(conversation) &&
                row.seqNumber()>0 && row.replyIdentityKnown()).isPresent();
    }

    /**
     * Apply a selected, authenticated content snapshot without moving the
     * cumulative delivery cursor. Its watermark is not a delivery receipt.
     */
    public synchronized void acceptContentSnapshot(ContentSnapshotPayload snapshot) throws SQLException {
        Objects.requireNonNull(snapshot,"snapshot");
        transaction(() -> {
            var original=requireMutationParent(snapshot.conversationId(),snapshot.messageId(),
                    snapshot.mutationSeq(),snapshot.mutationActorUserId(),snapshot.deleted());
            if (original.seqNumber()!=snapshot.sendSeq() ||
                    !original.senderId().equals(snapshot.senderUserId()) ||
                    !original.replyIdentityKnown() ||
                    !Objects.equals(original.replyToMessageId(),snapshot.replyToMessageId()))
                throw new SQLException("Selected content snapshot conflicts with committed send identity");
            // A snapshot contains no event UUID. Empty event_id is explicit
            // absence; a later exact live event can attach its real UUID.
            applyPresentationMutation(original,snapshot.mutationSeq(),"",snapshot.mutationActorUserId(),
                    snapshot.editedAt(),snapshot.deleted(),snapshot.content(),false);
        });
    }

    private StoredMessage requireMutationParent(UUID conversationId,UUID messageId,long seq,
            String actor,boolean deleted) throws SQLException {
        var original=messageById(messageId).orElseThrow(
                () -> new SQLException("Mutation parent is not locally committed"));
        if (!original.conversationId().equals(conversationId) || original.seqNumber()<=0 ||
                seq<=original.seqNumber() || (!deleted && !Objects.equals(original.senderId(),actor)))
            throw new SQLException("Mutation parent or actor conflicts with committed send");
        return original;
    }

    private void applyPresentationMutation(StoredMessage original,long mutationSeq,String eventId,
            String actorId,long timestamp,boolean deleted,String content,boolean advanceCursor) throws SQLException {
        UUID conversationId=original.conversationId(),messageId=original.messageId();
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT 1 FROM messages WHERE conversation_id=? AND seq_number=?
                UNION ALL
                SELECT 1 FROM message_presentation p JOIN messages m ON m.message_id=p.message_id
                WHERE m.conversation_id=? AND p.mutation_seq=? AND p.message_id<>? LIMIT 1
                """)) {
            ps.setString(1,conversationId.toString()); ps.setLong(2,mutationSeq);
            ps.setString(3,conversationId.toString()); ps.setLong(4,mutationSeq);
            ps.setString(5,messageId.toString());
            try (ResultSet rs=ps.executeQuery()) {
                if (rs.next()) throw new SQLException("Mutation conflicts with another committed event");
            }
        }
        boolean stale=false;
        String effectiveEvent=eventId;
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT * FROM message_presentation WHERE message_id=?")) {
            ps.setString(1,messageId.toString());
            try (ResultSet rs=ps.executeQuery()) {
                if (rs.next()) {
                    long prior=rs.getLong("mutation_seq");
                    if (mutationSeq<prior) stale=true;
                    else if (mutationSeq==prior) {
                        String priorId=rs.getString("event_id");
                        if ((!eventId.isEmpty() && !priorId.isEmpty() && !eventId.equals(priorId)) ||
                                !actorId.equals(rs.getString("actor_id")) ||
                                timestamp!=rs.getLong("mutated_at") ||
                                deleted!=(rs.getInt("deleted")==1) ||
                                !content.equals(rs.getString("content")))
                            throw new SQLException("Conflicting duplicate message mutation");
                        if (effectiveEvent.isEmpty()) effectiveEvent=priorId;
                    } else if (rs.getInt("deleted")==1) {
                        throw new SQLException("Deleted message cannot accept a later mutation");
                    }
                }
            }
        }
        if (!stale) {
            try (PreparedStatement ps=connection.prepareStatement("""
                    INSERT INTO message_presentation(message_id,mutation_seq,event_id,actor_id,mutated_at,deleted,content)
                    VALUES(?,?,?,?,?,?,?)
                    ON CONFLICT(message_id) DO UPDATE SET mutation_seq=excluded.mutation_seq,
                      event_id=excluded.event_id, actor_id=excluded.actor_id, mutated_at=excluded.mutated_at,
                      deleted=excluded.deleted, content=excluded.content
                    """)) {
                ps.setString(1,messageId.toString()); ps.setLong(2,mutationSeq);
                ps.setString(3,effectiveEvent); ps.setString(4,actorId);
                ps.setLong(5,timestamp); ps.setInt(6,deleted?1:0); ps.setString(7,content);
                ps.executeUpdate();
            }
        }
        if (advanceCursor) updateConversationLastSeq(conversationId,mutationSeq);
    }

    private StoredMessage mapRenderedMessage(ResultSet rs) throws SQLException {
        StoredMessage original=mapMessage(rs);
        if (rs.getString("rendered_content") == null) return original;
        boolean deleted=rs.getInt("rendered_deleted")==1;
        return new StoredMessage(original.messageId(),original.conversationId(),original.senderId(),
                original.seqNumber(),deleted?"[Message deleted]":rs.getString("rendered_content"),
                original.timestamp(),original.status(),deleted?null:original.attachmentId(),
                deleted?null:original.attachmentName(),deleted?0L:original.attachmentSize(),
                original.replyToMessageId(),original.replyIdentityKnown());
    }

    /** The current presentation; historical sequence remains the original send sequence. */
    public synchronized List<StoredMessage> getMessages(UUID convId, int limit, long beforeSeq) throws SQLException {
        List<StoredMessage> list = new ArrayList<>();
        // Local tentative rows have seq=0, not a historical server sequence.
        // Include them at the newest edge only, with a stable local order.
        String base = "SELECT m.*, p.content AS rendered_content, p.deleted AS rendered_deleted " +
                "FROM messages m LEFT JOIN message_presentation p ON p.message_id=m.message_id ";
        String sql = beforeSeq > 0
                ? base + "WHERE m.conversation_id = ? AND m.seq_number > 0 AND m.seq_number < ? ORDER BY m.seq_number DESC LIMIT ?;"
                : base + "WHERE m.conversation_id = ? ORDER BY (m.seq_number = 0) DESC, m.seq_number DESC, m.timestamp DESC, m.message_id DESC LIMIT ?;";

        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, convId.toString());
            if (beforeSeq > 0) {
                ps.setLong(2, beforeSeq);
                ps.setInt(3, limit);
            } else {
                ps.setInt(2, limit);
            }

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRenderedMessage(rs));
                }
            }
        }
        return list;
    }

    public synchronized void updateMessageStatus(UUID msgId, MessageDeliveryStatus status) throws SQLException {
        String sql = "UPDATE messages SET status = ? WHERE message_id = ?;";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, status.name());
            ps.setString(2, msgId.toString());
            ps.executeUpdate();
        }
    }

    // --- Outbox ---

    @FunctionalInterface
    private interface SqlWork {
        void run() throws SQLException;
    }

    // One JDBC connection, serialized by the public synchronized entry points.
    private void transaction(SqlWork work) throws SQLException {
        if (!connection.getAutoCommit()) {
            throw new SQLException("Nested client storage transaction");
        }
        connection.setAutoCommit(false);
        boolean ended = false;
        try {
            work.run();
            connection.commit();
            ended = true;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                connection.rollback();
                ended = true;
            } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
                // Never enable autocommit on an unconfirmed rollback.
                try {
                    connection.close();
                } catch (SQLException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            throw failure;
        } finally {
            if (ended) {
                connection.setAutoCommit(true);
            }
        }
    }

    private static SendMessageCommand decodeSend(OutboxItem item) throws SQLException {
        try {
            var bytes = ByteBuffer.wrap(item.payload());
            var decoded = DomainCommandCodec.decode(bytes);
            if (bytes.hasRemaining() || !(decoded instanceof SendMessageCommand send)
                    || item.commandType() != CommandType.SEND_MESSAGE
                    || !Objects.equals(item.clientMessageId(), send.clientMessageId())
                    || !Objects.equals(item.conversationId(), send.conversationId())) {
                throw new SQLException("Outbox envelope does not match send command");
            }
            return send;
        } catch (RuntimeException malformed) {
            throw new SQLException("Malformed outbox send command", malformed);
        }
    }

    private static boolean matchesMessage(StoredMessage msg, SendMessageCommand send) {
        return msg.messageId().equals(send.messageId())
                && msg.conversationId().equals(send.conversationId())
                && Objects.equals(msg.senderId(), send.callerUserId())
                && Objects.equals(msg.content(), send.content())
                && Objects.equals(msg.attachmentId(), send.attachment() == null ? null : send.attachment().attachmentId())
                && Objects.equals(msg.attachmentName(), send.attachment() == null ? null : send.attachment().fileName())
                && msg.attachmentSize() == (send.attachment() == null ? 0 : send.attachment().sizeBytes())
                && (!msg.replyIdentityKnown() || Objects.equals(msg.replyToMessageId(),send.replyToMessageId()));
    }

    private static boolean sameCommand(OutboxItem a, OutboxItem b) {
        return a.clientMessageId().equals(b.clientMessageId())
                && a.commandType() == b.commandType()
                && Objects.equals(a.conversationId(), b.conversationId())
                && Arrays.equals(a.payload(), b.payload());
    }

    private Optional<StoredMessage> messageById(UUID id) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT * FROM messages WHERE message_id = ?")) {
            ps.setString(1, id.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapMessage(rs)) : Optional.empty();
            }
        }
    }

    private Optional<OutboxItem> outboxById(String id) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT * FROM outbox WHERE client_message_id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                String conv = rs.getString("conversation_id");
                return Optional.of(new OutboxItem(id, CommandType.valueOf(rs.getString("command_type")),
                        conv == null ? null : UUID.fromString(conv), rs.getBytes("payload"),
                        rs.getLong("created_at"), rs.getInt("retry_count")));
            }
        }
    }

    /**
     * Persist both the local tentative message and the immutable command before
     * any caller reports acceptance or sends it to the server.
     */
    public synchronized void persistPendingMessage(StoredMessage msg, OutboxItem item) throws SQLException {
        SendMessageCommand send = decodeSend(item);
        if (msg.status() != MessageDeliveryStatus.PENDING_OUTBOX || msg.seqNumber() != 0
                || !matchesMessage(msg, send)) {
            throw new SQLException("Tentative message does not match outbox command");
        }
        transaction(() -> {
            var existingItem = outboxById(item.clientMessageId());
            var existingMessage = messageById(msg.messageId());
            if (existingItem.isPresent()) {
                if (!sameCommand(existingItem.get(), item) || existingMessage.isEmpty()
                        || !matchesMessage(existingMessage.get(), send)) {
                    throw new SQLException("Conflicting pending message identity");
                }
                return; // An exact retry must not reset status or replace payload.
            }
            if (existingMessage.isPresent()) {
                throw new SQLException("Message identity already exists");
            }
            saveMessage(msg.withReplyIdentity(send.replyToMessageId()));
            enqueueOutbox(item);
        });
    }

    /**
     * Validate a queued message against its exact stored envelope and local
     * record before attempting a background send. A settled item is skipped.
     */
    public synchronized boolean isCurrentQueuedMessage(OutboxItem item) throws SQLException {
        SendMessageCommand send = decodeSend(item);
        var existing = outboxById(item.clientMessageId());
        if (existing.isEmpty()) return false;
        if (!sameCommand(existing.get(), item)) {
            throw new SQLException("Outbox command changed");
        }
        if (messageById(send.messageId()).filter(msg -> matchesMessage(msg, send)).isEmpty()) {
            throw new SQLException("Outbox command has no matching message");
        }
        return true;
    }

    /**
     * Apply an authoritative command result and consume its exact outbox record
     * in one transaction. An already consumed result is an idempotent no-op.
     */
    public synchronized void resolveQueuedMessage(OutboxItem item, boolean accepted) throws SQLException {
        // Legacy local callers have no sequence-bearing receipt.
        resolveQueuedMessage(item, accepted, 0L);
    }

    /**
     * Bind a real server receipt to the immutable queued identity and persist
     * its assigned sequence, even if the conversation event never arrives.
     */
    public synchronized void resolveQueuedMessage(OutboxItem item, CommandResultPayload result) throws SQLException {
        settleQueuedMessage(item, result);
    }

    /**
     * Reports a newly committed terminal local settlement. An uncertain or
     * previously consumed result produces no notification-worthy transition.
     */
    public synchronized boolean settleQueuedMessage(OutboxItem item, CommandResultPayload result) throws SQLException {
        if (result.isOutcomeUncertain()) {
            // A timeout is not a terminal rejection. Check the same immutable
            // identity but preserve the row and command for reconciliation.
            isCurrentQueuedMessage(item);
            return false;
        }
        SendMessageCommand send = decodeSend(item);
        long assigned = result.isSuccess() ? result.assignedSeq() : 0L;
        if (result.isSuccess() && (assigned <= 0 || !Arrays.equals(result.payload(),
                send.messageId().toString().getBytes(StandardCharsets.UTF_8)))) {
            throw new SQLException("Successful receipt lacks matching message identity or assigned sequence");
        }
        return resolveQueuedMessage(item, result.isSuccess(), assigned);
    }

    private boolean resolveQueuedMessage(OutboxItem item, boolean accepted, long assignedSeq) throws SQLException {
        SendMessageCommand send = decodeSend(item);
        boolean[] settled = {false};
        transaction(() -> {
            var existing = outboxById(item.clientMessageId());
            if (existing.isEmpty()) return;
            if (!sameCommand(existing.get(), item)) {
                throw new SQLException("Outbox command changed before resolution");
            }
            StoredMessage msg = messageById(send.messageId()).orElseThrow(
                    () -> new SQLException("Outbox command has no matching message"));
            if (!matchesMessage(msg, send)) {
                throw new SQLException("Outbox command does not match message");
            }
            // A delivered/read event may already have raced ahead of the ACK.
            // A receipt assigns this message's sequence, not the contiguous
            // subscription cursor (earlier unseen events may still exist).
            if (accepted && assignedSeq > 0) {
                if (msg.seqNumber() != 0 && msg.seqNumber() != assignedSeq) {
                    throw new SQLException("Receipt disagrees with cached message sequence");
                }
                try (PreparedStatement ps = connection.prepareStatement(
                        "UPDATE messages SET seq_number = ? WHERE message_id = ?")) {
                    ps.setLong(1, assignedSeq);
                    ps.setString(2, msg.messageId().toString());
                    ps.executeUpdate();
                }
            }
            if (msg.status() == MessageDeliveryStatus.PENDING_OUTBOX
                    || (accepted && msg.status() == MessageDeliveryStatus.FAILED)) {
                updateMessageStatus(msg.messageId(), accepted
                        ? MessageDeliveryStatus.COMMITTED : MessageDeliveryStatus.FAILED);
            }
            removeOutbox(item.clientMessageId());
            settled[0] = true;
        });
        // transaction() returned only after the local commit.
        return settled[0];
    }


    public synchronized void enqueueOutbox(OutboxItem item) throws SQLException {
        String sql = """
            INSERT INTO outbox (client_message_id, command_type, conversation_id, payload, created_at, retry_count)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(client_message_id) DO UPDATE SET
                retry_count = outbox.retry_count + 1;
        """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, item.clientMessageId());
            ps.setString(2, item.commandType().name());
            ps.setString(3, item.conversationId() != null ? item.conversationId().toString() : null);
            ps.setBytes(4, item.payload());
            ps.setLong(5, item.createdAt());
            ps.setInt(6, item.retryCount());
            ps.executeUpdate();
        }
    }

    public synchronized List<OutboxItem> getPendingOutbox() throws SQLException {
        List<OutboxItem> list = new ArrayList<>();
        String sql = """
            SELECT o.*, q.enqueue_seq AS durable_enqueue_seq
            FROM outbox o
            LEFT JOIN outbox_enqueue_order q ON q.client_message_id = o.client_message_id
            ORDER BY q.enqueue_seq ASC;
            """;
        try (PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rs.getLong("durable_enqueue_seq");
                if (rs.wasNull()) throw new SQLException("Outbox command has no durable enqueue order");
                String convIdStr = rs.getString("conversation_id");
                UUID convId = convIdStr != null ? UUID.fromString(convIdStr) : null;
                list.add(new OutboxItem(
                        rs.getString("client_message_id"),
                        CommandType.valueOf(rs.getString("command_type")),
                        convId,
                        rs.getBytes("payload"),
                        rs.getLong("created_at"),
                        rs.getInt("retry_count")
                ));
            }
        }
        return list;
    }

    public synchronized void removeOutbox(String clientMessageId) throws SQLException {
        String sql = "DELETE FROM outbox WHERE client_message_id = ?;";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, clientMessageId);
            ps.executeUpdate();
        }
    }

    public synchronized void incrementOutboxRetry(String clientMessageId) throws SQLException {
        String sql = "UPDATE outbox SET retry_count = retry_count + 1 WHERE client_message_id = ?;";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, clientMessageId);
            ps.executeUpdate();
        }
    }

    // --- Contacts ---

    public synchronized void saveContact(StoredContact contact) throws SQLException {
        String sql = """
            INSERT INTO contacts (user_id, username, display_name, bio, avatar_url, is_friend, is_blocked)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(user_id) DO UPDATE SET
                username = excluded.username,
                display_name = excluded.display_name,
                bio = excluded.bio,
                avatar_url = excluded.avatar_url,
                is_friend = excluded.is_friend,
                is_blocked = excluded.is_blocked;
        """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, contact.userId());
            ps.setString(2, contact.username());
            ps.setString(3, contact.displayName());
            ps.setString(4, contact.bio());
            ps.setString(5, contact.avatarUrl());
            ps.setInt(6, contact.isFriend() ? 1 : 0);
            ps.setInt(7, contact.isBlocked() ? 1 : 0);
            ps.executeUpdate();
        }
    }

    public synchronized List<StoredContact> getAllContacts() throws SQLException {
        List<StoredContact> list = new ArrayList<>();
        String sql = "SELECT * FROM contacts ORDER BY username ASC;";
        try (PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new StoredContact(
                        rs.getString("user_id"),
                        rs.getString("username"),
                        rs.getString("display_name"),
                        rs.getString("bio"),
                        rs.getString("avatar_url"),
                        rs.getInt("is_friend") == 1,
                        rs.getInt("is_blocked") == 1
                ));
            }
        }
        return list;
    }

    // --- Sync State ---

    public synchronized void setSyncState(String key, String value) throws SQLException {
        String sql = """
            INSERT INTO sync_state (key, value) VALUES (?, ?)
            ON CONFLICT(key) DO UPDATE SET value = excluded.value;
        """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    public synchronized Optional<String> getSyncState(String key) throws SQLException {
        String sql = "SELECT value FROM sync_state WHERE key = ?;";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(rs.getString("value"));
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public synchronized void close() throws SQLException {
        if (connection != null && !connection.isClosed()) {
            connection.close();
            log.info("Closed SQLite client storage at {}", dbPath);
        }
    }

    private StoredConversation mapConversation(ResultSet rs) throws SQLException {
        return new StoredConversation(
                UUID.fromString(rs.getString("conversation_id")),
                ConversationType.valueOf(rs.getString("type")),
                rs.getString("title"),
                rs.getLong("created_at"),
                rs.getLong("last_seq"),
                rs.getInt("unread_count")
        );
    }

    private StoredMessage mapMessage(ResultSet rs) throws SQLException {
        String attIdStr = rs.getString("attachment_id");
        UUID attId = attIdStr != null ? UUID.fromString(attIdStr) : null;
        String replyId = rs.getString("reply_to_message_id");
        return new StoredMessage(
                UUID.fromString(rs.getString("message_id")),
                UUID.fromString(rs.getString("conversation_id")),
                rs.getString("sender_id"),
                rs.getLong("seq_number"),
                rs.getString("content"),
                rs.getLong("timestamp"),
                MessageDeliveryStatus.valueOf(rs.getString("status")),
                attId,
                rs.getString("attachment_name"),
                rs.getLong("attachment_size"),
                replyId==null?null:UUID.fromString(replyId),rs.getInt("reply_identity_known")==1
        );
    }
}
