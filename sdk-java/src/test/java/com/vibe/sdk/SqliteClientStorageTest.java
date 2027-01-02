package com.vibe.sdk;

import com.vibe.domain.command.SendMessageCommand;
import com.vibe.domain.entity.ConversationType;
import com.vibe.protocol.ErrorCode;
import com.vibe.protocol.payload.CommandType;
import com.vibe.protocol.payload.CommandResultPayload;
import com.vibe.sdk.storage.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqliteClientStorageTest {

    private SqliteClientStorage storage;

    @BeforeEach
    void setUp(@TempDir Path tempDir) throws Exception {
        storage = new SqliteClientStorage(tempDir, "test-client");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (storage != null) {
            storage.close();
        }
    }

    @Test
    void testConversationAndMessageStorage() throws Exception {
        UUID convId = UUID.randomUUID();
        StoredConversation conv = new StoredConversation(
                convId, ConversationType.DIRECT, "Alice & Bob",
                System.currentTimeMillis(), 0L, 0
        );
        storage.saveConversation(conv);

        Optional<StoredConversation> loadedConv = storage.getConversation(convId);
        assertThat(loadedConv).isPresent();
        assertThat(loadedConv.get().title()).isEqualTo("Alice & Bob");

        // Save messages
        UUID msg1 = UUID.randomUUID();
        UUID msg2 = UUID.randomUUID();
        storage.saveMessage(new StoredMessage(
                msg1, convId, "u-alice", 1L, "Hello Bob!",
                System.currentTimeMillis(), MessageDeliveryStatus.COMMITTED,
                null, null, 0
        ));
        storage.saveMessage(new StoredMessage(
                msg2, convId, "u-bob", 2L, "Hey Alice!",
                System.currentTimeMillis(), MessageDeliveryStatus.COMMITTED,
                null, null, 0
        ));

        List<StoredMessage> messages = storage.getMessages(convId, 10, 0);
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).seqNumber()).isEqualTo(2L);
        assertThat(messages.get(1).seqNumber()).isEqualTo(1L);

        // Update status
        storage.updateMessageStatus(msg1, MessageDeliveryStatus.READ);
        List<StoredMessage> updated = storage.getMessages(convId, 10, 0);
        assertThat(updated.stream().filter(m -> m.messageId().equals(msg1)).findFirst().get().status())
                .isEqualTo(MessageDeliveryStatus.READ);
    }

    @Test
    void testOfflineOutboxQueueingAndRemoval() throws Exception {
        UUID convId = UUID.randomUUID();
        OutboxItem item1 = new OutboxItem(
                "out-1", CommandType.SEND_MESSAGE, convId,
                new byte[]{1, 2, 3}, System.currentTimeMillis(), 0
        );
        OutboxItem item2 = new OutboxItem(
                "out-2", CommandType.SEND_MESSAGE, convId,
                new byte[]{4, 5, 6}, System.currentTimeMillis() + 10, 0
        );

        storage.enqueueOutbox(item1);
        storage.enqueueOutbox(item2);

        List<OutboxItem> pending = storage.getPendingOutbox();
        assertThat(pending).hasSize(2);
        assertThat(pending.get(0).clientMessageId()).isEqualTo("out-1");

        storage.removeOutbox("out-1");
        List<OutboxItem> remaining = storage.getPendingOutbox();
        assertThat(remaining).hasSize(1);
        assertThat(remaining.get(0).clientMessageId()).isEqualTo("out-2");
    }

    @Test
    void pendingMessageAndAcknowledgmentSurviveTransactionFailures(@TempDir Path directory) throws Exception {
        try (SqliteClientStorage db = new SqliteClientStorage(directory, "atomic")) {
            UUID conv = UUID.randomUUID();
            long now = System.currentTimeMillis();
            db.saveConversation(new StoredConversation(conv, ConversationType.GROUP, "fixture", now, 0, 0));
            var first = new SendMessageCommand(UUID.randomUUID(), now, "u-fixture", "device", "m-first",
                    UUID.randomUUID(), conv, "first", null);
            var second = new SendMessageCommand(UUID.randomUUID(), now + 1, "u-fixture", "device", "m-second",
                    UUID.randomUUID(), conv, "second", null);
            var firstItem = outbox(first);
            var secondItem = outbox(second);
            String url = "jdbc:sqlite:" + directory.resolve("atomic.db").toAbsolutePath();

            db.persistPendingMessage(pending(first), firstItem);
            db.persistPendingMessage(pending(first), firstItem);
            assertThat(db.getPendingOutbox()).hasSize(1);
            assertThat(db.getPendingOutbox().getFirst().retryCount()).isZero();
            assertThat(db.getMessages(conv, 10, 0)).hasSize(1);

            // Refuse changed bytes under the same client identity.
            var conflict = new SendMessageCommand(first.commandId(), now, first.callerUserId(),
                    first.callerDeviceId(), first.clientMessageId(), first.messageId(),
                    conv, "changed", null);
            assertThatThrownBy(() -> db.persistPendingMessage(pending(conflict), outbox(conflict)))
                    .isInstanceOf(SQLException.class);
            assertThat(db.isCurrentQueuedMessage(firstItem)).isTrue();

            try (var jdbc = DriverManager.getConnection(url); var stmt = jdbc.createStatement()) {
                stmt.execute("CREATE TRIGGER refuse_insert BEFORE INSERT ON outbox "
                        + "BEGIN SELECT RAISE(ABORT, 'insert fixture'); END");
            }
            assertThatThrownBy(() -> db.persistPendingMessage(pending(second), secondItem))
                    .isInstanceOf(SQLException.class);
            assertThat(db.getMessages(conv, 10, 0)).extracting(StoredMessage::messageId).containsExactly(first.messageId());
            assertThat(db.getPendingOutbox()).extracting(OutboxItem::clientMessageId).containsExactly("m-first");
            try (var jdbc = DriverManager.getConnection(url); var stmt = jdbc.createStatement()) {
                stmt.execute("DROP TRIGGER refuse_insert");
            }
            db.persistPendingMessage(pending(second), secondItem);

            // The status update happens before DELETE; a failed DELETE must
            // roll back that update, retaining the exact original payload.
            try (var jdbc = DriverManager.getConnection(url); var stmt = jdbc.createStatement()) {
                stmt.execute("CREATE TRIGGER refuse_delete BEFORE DELETE ON outbox "
                        + "BEGIN SELECT RAISE(ABORT, 'delete fixture'); END");
            }
            assertThatThrownBy(() -> db.resolveQueuedMessage(firstItem, true)).isInstanceOf(SQLException.class);
            assertThat(status(db, conv, first.messageId())).isEqualTo(MessageDeliveryStatus.PENDING_OUTBOX);
            assertThat(db.isCurrentQueuedMessage(firstItem)).isTrue();
            assertThat(db.getPendingOutbox()).hasSize(2);
            try (var reopened = new SqliteClientStorage(directory, "atomic")) {
                assertThat(status(reopened, conv, first.messageId())).isEqualTo(MessageDeliveryStatus.PENDING_OUTBOX);
                assertThat(reopened.getPendingOutbox().getFirst().payload()).isEqualTo(firstItem.payload());
            }
            try (var jdbc = DriverManager.getConnection(url); var stmt = jdbc.createStatement()) {
                stmt.execute("DROP TRIGGER refuse_delete");
            }
            db.resolveQueuedMessage(firstItem, true);
            assertThat(status(db, conv, first.messageId())).isEqualTo(MessageDeliveryStatus.COMMITTED);
            db.resolveQueuedMessage(firstItem, false);
            assertThat(status(db, conv, first.messageId())).isEqualTo(MessageDeliveryStatus.COMMITTED);
            assertThat(db.isCurrentQueuedMessage(firstItem)).isFalse();
            assertThat(db.getPendingOutbox()).extracting(OutboxItem::clientMessageId).containsExactly("m-second");

            db.resolveQueuedMessage(secondItem, false);
            assertThat(status(db, conv, second.messageId())).isEqualTo(MessageDeliveryStatus.FAILED);
            assertThat(db.getPendingOutbox()).isEmpty();
        }
        // A fresh process connection observes the same terminal states.
        try (var reopened = new SqliteClientStorage(directory, "atomic")) {
            var conv = reopened.getAllConversations().getFirst().conversationId();
            assertThat(reopened.getMessages(conv, 10, 0)).extracting(StoredMessage::status)
                    .containsExactlyInAnyOrder(MessageDeliveryStatus.COMMITTED, MessageDeliveryStatus.FAILED);
            assertThat(reopened.getPendingOutbox()).isEmpty();
        }
    }

    @Test
    void lateOutboxResultCannotDowngradeDeliveredMessage(@TempDir Path directory) throws Exception {
        try (var db = new SqliteClientStorage(directory, "delivered")) {
            var conv = UUID.randomUUID();
            long now = System.currentTimeMillis();
            db.saveConversation(new StoredConversation(conv, ConversationType.GROUP, "fixture", now, 0, 0));
            for (boolean accepted : new boolean[]{true, false}) {
                var cmd = new SendMessageCommand(UUID.randomUUID(), now, "u-fixture", "device",
                        "m-" + accepted, UUID.randomUUID(), conv, "message", null);
                var item = outbox(cmd);
                db.persistPendingMessage(pending(cmd), item);
                db.updateMessageStatus(cmd.messageId(), MessageDeliveryStatus.DELIVERED);
                db.resolveQueuedMessage(item, accepted);
                assertThat(status(db, conv, cmd.messageId())).isEqualTo(MessageDeliveryStatus.DELIVERED);
                assertThat(db.isCurrentQueuedMessage(item)).isFalse();
            }
        }
    }

    private static StoredMessage pending(SendMessageCommand cmd) {
        return new StoredMessage(cmd.messageId(), cmd.conversationId(), cmd.callerUserId(), 0,
                cmd.content(), cmd.timestamp(), MessageDeliveryStatus.PENDING_OUTBOX, null, null, 0);
    }

    private static OutboxItem outbox(SendMessageCommand cmd) {
        var encoded = cmd.encode();
        byte[] payload = new byte[encoded.remaining()];
        encoded.get(payload);
        return new OutboxItem(cmd.clientMessageId(), CommandType.SEND_MESSAGE,
                cmd.conversationId(), payload, cmd.timestamp(), 0);
    }

    private static MessageDeliveryStatus status(SqliteClientStorage db, UUID conv, UUID message) throws SQLException {
        return db.getMessages(conv, 10, 0).stream().filter(m -> m.messageId().equals(message))
                .findFirst().orElseThrow().status();
    }

    @Test
    void testContactsAndSyncState() throws Exception {
        StoredContact contact = new StoredContact(
                "u-charlie", "charlie", "Charlie Brown",
                "Peanuts", "avatar.jpg", true, false
        );
        storage.saveContact(contact);

        List<StoredContact> contacts = storage.getAllContacts();
        assertThat(contacts).hasSize(1);
        assertThat(contacts.get(0).displayName()).isEqualTo("Charlie Brown");

        storage.setSyncState("last_sync", "1720000000");
        assertThat(storage.getSyncState("last_sync")).contains("1720000000");
    }

    @Test
    void sequenceReceiptAndOutboxDeletionAreAtomicAndIdentityBound(@TempDir Path directory) throws Exception {
        UUID conv = UUID.randomUUID();
        long now = System.currentTimeMillis();
        var first = new SendMessageCommand(UUID.randomUUID(), now, "u-fixture", "device",
                "receipt-first", UUID.randomUUID(), conv, "first", null);
        var second = new SendMessageCommand(UUID.randomUUID(), now + 1, "u-fixture", "device",
                "receipt-second", UUID.randomUUID(), conv, "second", null);
        var item = outbox(first);
        var other = outbox(second);
        byte[] matching = first.messageId().toString().getBytes(StandardCharsets.UTF_8);
        var result = CommandResultPayload.success(7, now, matching);
        try (var db = new SqliteClientStorage(directory, "receipt-atomic")) {
            db.saveConversation(new StoredConversation(conv, ConversationType.GROUP, "fixture", now, 0, 0));
            db.persistPendingMessage(pending(first), item);
            assertThatThrownBy(() -> db.resolveQueuedMessage(item,
                    CommandResultPayload.success(7, now, new byte[]{1,2,3}))).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> db.resolveQueuedMessage(item,
                    CommandResultPayload.success(0, now, matching))).isInstanceOf(SQLException.class);
            assertThat(db.getPendingOutbox()).hasSize(1);
            String url = "jdbc:sqlite:" + db.databasePath().toAbsolutePath();
            try (var jdbc = DriverManager.getConnection(url); var stmt = jdbc.createStatement()) {
                stmt.execute("CREATE TRIGGER refuse_receipt_delete BEFORE DELETE ON outbox "
                        + "BEGIN SELECT RAISE(ABORT, 'receipt delete fixture'); END");
            }
            assertThatThrownBy(() -> db.resolveQueuedMessage(item, result)).isInstanceOf(SQLException.class);
            assertThat(db.getMessages(conv, 10, 0).getFirst().seqNumber()).isZero();
            assertThat(db.getMessages(conv, 10, 0).getFirst().status()).isEqualTo(MessageDeliveryStatus.PENDING_OUTBOX);
            assertThat(db.getPendingOutbox()).hasSize(1);
            try (var jdbc = DriverManager.getConnection(url); var stmt = jdbc.createStatement()) {
                stmt.execute("DROP TRIGGER refuse_receipt_delete");
            }
            db.resolveQueuedMessage(item, result);
            assertThat(db.getMessages(conv, 10, 0).getFirst().seqNumber()).isEqualTo(7);
            assertThat(db.getMessages(conv, 10, 0).getFirst().status()).isEqualTo(MessageDeliveryStatus.COMMITTED);
            assertThat(db.getConversation(conv).orElseThrow().lastSeq()).isZero();

            db.persistPendingMessage(pending(second), other);
            db.saveMessage(new StoredMessage(second.messageId(), conv, second.callerUserId(), 9,
                    second.content(), second.timestamp(), MessageDeliveryStatus.DELIVERED, null, null, 0));
            byte[] otherId = second.messageId().toString().getBytes(StandardCharsets.UTF_8);
            assertThatThrownBy(() -> db.resolveQueuedMessage(other,
                    CommandResultPayload.success(8, now, otherId))).isInstanceOf(SQLException.class);
            assertThat(db.isCurrentQueuedMessage(other)).isTrue();
            db.resolveQueuedMessage(other, CommandResultPayload.success(9, now, otherId));
            assertThat(db.getMessages(conv, 10, 0).getFirst().status()).isEqualTo(MessageDeliveryStatus.DELIVERED);
            assertThat(db.getPendingOutbox()).isEmpty();
        }
        try (var db = new SqliteClientStorage(directory, "receipt-atomic")) {
            assertThat(db.getMessages(conv, 10, 0)).extracting(StoredMessage::seqNumber).containsExactly(9L, 7L);
            assertThat(db.getPendingOutbox()).isEmpty();
        }
    }

    @Test
    void latestMessagesPlaceTentativeRowsAfterCommittedHistoryWithoutPollutingCursorPages() throws Exception {
        UUID conv = UUID.randomUUID();
        storage.saveConversation(new StoredConversation(conv, ConversationType.GROUP, "Ordering", 100, 2, 0));
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        storage.saveMessage(new StoredMessage(first, conv, "u", 1, "first", 101,
                MessageDeliveryStatus.COMMITTED, null, null, 0));
        storage.saveMessage(new StoredMessage(second, conv, "u", 2, "second", 102,
                MessageDeliveryStatus.COMMITTED, null, null, 0));
        var pending1 = new SendMessageCommand(UUID.randomUUID(), 103L, "u", "device", "local-1",
                UUID.randomUUID(), conv, "pending 1", null);
        var pending2 = new SendMessageCommand(UUID.randomUUID(), 104L, "u", "device", "local-2",
                UUID.randomUUID(), conv, "pending 2", null);
        storage.persistPendingMessage(pending(pending1), outbox(pending1));
        storage.persistPendingMessage(pending(pending2), outbox(pending2));
        assertThat(storage.getMessages(conv, 10, 0)).extracting(StoredMessage::messageId)
                .containsExactly(pending2.messageId(), pending1.messageId(), second, first);
        assertThat(storage.getMessages(conv, 10, 2)).extracting(StoredMessage::messageId)
                .containsExactly(first);
        assertThat(storage.getMessages(conv, 1, 0)).extracting(StoredMessage::messageId)
                .containsExactly(pending2.messageId());
    }

    @Test
    void uncertainDurabilityResultRetainsExactCommandAcrossReopen(@TempDir Path directory) throws Exception {
        UUID conv = UUID.randomUUID();
        long now = System.currentTimeMillis();
        var send = new SendMessageCommand(UUID.randomUUID(), now, "u-fixture", "device",
                "uncertain-durability", UUID.randomUUID(), conv, "pending", null);
        var denied = new SendMessageCommand(UUID.randomUUID(), now + 1, "u-fixture", "device",
                "definitive-rejection", UUID.randomUUID(), conv, "denied", null);
        var item = outbox(send);
        var rejected = outbox(denied);
        try (var db = new SqliteClientStorage(directory, "uncertain")) {
            db.saveConversation(new StoredConversation(conv, ConversationType.GROUP, "fixture", now, 0, 0));
            db.persistPendingMessage(pending(send), item);
            db.resolveQueuedMessage(item, CommandResultPayload.failure(
                    ErrorCode.DURABILITY_TIMEOUT.code(), new byte[0]));
            assertThat(db.getPendingOutbox()).singleElement().satisfies(retained -> {
                assertThat(retained.clientMessageId()).isEqualTo(item.clientMessageId());
                assertThat(retained.payload()).isEqualTo(item.payload());
            });
            assertThat(status(db, conv, send.messageId())).isEqualTo(MessageDeliveryStatus.PENDING_OUTBOX);
            db.persistPendingMessage(pending(denied), rejected);
            db.resolveQueuedMessage(rejected, CommandResultPayload.failure(
                    ErrorCode.DOMAIN_NOT_A_MEMBER.code(), new byte[0]));
            assertThat(status(db, conv, denied.messageId())).isEqualTo(MessageDeliveryStatus.FAILED);
            assertThat(db.getPendingOutbox()).hasSize(1);
        }
        try (var reopened = new SqliteClientStorage(directory, "uncertain")) {
            var retained = reopened.getPendingOutbox().getFirst();
            assertThat(retained.payload()).isEqualTo(item.payload());
            reopened.resolveQueuedMessage(retained, CommandResultPayload.success(
                    11, now, send.messageId().toString().getBytes(StandardCharsets.UTF_8)));
            assertThat(reopened.getPendingOutbox()).isEmpty();
            assertThat(status(reopened, conv, send.messageId())).isEqualTo(MessageDeliveryStatus.COMMITTED);
            assertThat(reopened.getMessages(conv, 10, 0)).filteredOn(row -> row.messageId().equals(send.messageId()))
                    .singleElement().satisfies(row -> assertThat(row.seqNumber()).isEqualTo(11));
        }
    }

    @Test
    void settlementSignalRequiresNewCommittedTerminalTransaction(@TempDir Path directory) throws Exception {
        UUID conv = UUID.randomUUID();
        long now = System.currentTimeMillis();
        var send = new SendMessageCommand(UUID.randomUUID(), now, "u-fixture", "device",
                "settlement-signal", UUID.randomUUID(), conv, "queued", null);
        var item = outbox(send);
        try (var db = new SqliteClientStorage(directory, "settlement-signal")) {
            db.saveConversation(new StoredConversation(conv, ConversationType.GROUP, "fixture", now, 0, 0));
            db.persistPendingMessage(pending(send), item);
            assertThat(db.settleQueuedMessage(item, CommandResultPayload.failure(
                    ErrorCode.DURABILITY_TIMEOUT.code(), new byte[0]))).isFalse();
            var success = CommandResultPayload.success(7, now, send.messageId().toString()
                    .getBytes(StandardCharsets.UTF_8));
            try (var jdbc = DriverManager.getConnection("jdbc:sqlite:" + db.databasePath().toAbsolutePath());
                 var stmt = jdbc.createStatement()) {
                stmt.execute("CREATE TRIGGER refuse_settlement BEFORE DELETE ON outbox "
                        + "BEGIN SELECT RAISE(ABORT, 'settlement rollback'); END");
                assertThatThrownBy(() -> db.settleQueuedMessage(item, success)).isInstanceOf(SQLException.class);
                assertThat(db.getPendingOutbox()).hasSize(1);
                stmt.execute("DROP TRIGGER refuse_settlement");
            }
            assertThat(db.settleQueuedMessage(item, success)).isTrue();
            assertThat(db.settleQueuedMessage(item, success)).isFalse();
            assertThat(db.getPendingOutbox()).isEmpty();
        }
    }

    @Test
    void testDurableOutboxOrderSurvivesClockRollbackRetryAndVacuum(@TempDir Path directory) throws Exception {
        UUID conv = UUID.randomUUID();
        Path dbPath;
        try (SqliteClientStorage db = new SqliteClientStorage(directory, "queue-order")) {
            dbPath = db.databasePath();
            db.enqueueOutbox(new OutboxItem("first", CommandType.SEND_MESSAGE, conv, new byte[]{1}, 200L, 0));
            db.enqueueOutbox(new OutboxItem("second", CommandType.SEND_MESSAGE, conv, new byte[]{2}, 100L, 0));
            db.enqueueOutbox(new OutboxItem("third", CommandType.SEND_MESSAGE, conv, new byte[]{3}, 100L, 0));
            assertThat(db.getPendingOutbox()).extracting(OutboxItem::clientMessageId)
                    .as("Durable acceptance order, not wall clock")
                    .containsExactly("first","second","third");
            db.enqueueOutbox(new OutboxItem("second", CommandType.SEND_MESSAGE, conv, new byte[]{2}, 1L, 0));
            db.removeOutbox("first");
            db.enqueueOutbox(new OutboxItem("fourth", CommandType.SEND_MESSAGE, conv, new byte[]{4}, 50L, 0));
        }
        try (var raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             var stmt = raw.createStatement()) {
            stmt.execute("VACUUM");
        }
        try (SqliteClientStorage reopened = new SqliteClientStorage(directory, "queue-order")) {
            var pending = reopened.getPendingOutbox();
            assertThat(pending).extracting(OutboxItem::clientMessageId).containsExactly("second","third","fourth");
            assertThat(pending.getFirst().createdAt()).isEqualTo(100L);
            assertThat(pending.getFirst().retryCount()).isEqualTo(1);
            assertThat(pending.getFirst().payload()).isEqualTo(new byte[]{2});
            reopened.removeOutbox("third");
            assertThat(reopened.getPendingOutbox()).extracting(OutboxItem::clientMessageId)
                    .containsExactly("second","fourth");
        }
    }

    @Test
    void testLegacyOutboxPreservesPriorOrderingAndAppendsNewAcceptances(@TempDir Path directory) throws Exception {
        Path path = directory.resolve("legacy-order.db");
        UUID conv = UUID.randomUUID();
        try (var raw = DriverManager.getConnection("jdbc:sqlite:" + path);
             var stmt = raw.createStatement()) {
            stmt.execute("""
                    CREATE TABLE outbox(client_message_id TEXT PRIMARY KEY, command_type TEXT NOT NULL,
                        conversation_id TEXT, payload BLOB NOT NULL, created_at INTEGER NOT NULL,
                        retry_count INTEGER NOT NULL DEFAULT 0)
                    """);
            try (var insert = raw.prepareStatement("INSERT INTO outbox VALUES (?, 'SEND_MESSAGE', ?, ?, ?, ?)")) {
                String[] ids = {"legacy-late", "legacy-early", "legacy-tied"};
                long[] times = {200L,100L,100L};
                for (int i=0;i<ids.length;i++) {
                    insert.setString(1,ids[i]);insert.setString(2,conv.toString());
                    insert.setBytes(3,new byte[]{(byte)i});insert.setLong(4,times[i]);insert.setInt(5,i);
                    insert.executeUpdate();
                }
            }
        }
        try (SqliteClientStorage migrated = new SqliteClientStorage(directory,"legacy-order")) {
            assertThat(migrated.getPendingOutbox()).extracting(OutboxItem::clientMessageId)
                    .containsExactly("legacy-early","legacy-tied","legacy-late");
            migrated.enqueueOutbox(new OutboxItem("new-wake",CommandType.SEND_MESSAGE,conv,new byte[]{9},1L,0));
            assertThat(migrated.getPendingOutbox()).extracting(OutboxItem::clientMessageId)
                    .containsExactly("legacy-early","legacy-tied","legacy-late","new-wake");
        }
        try (SqliteClientStorage reopened = new SqliteClientStorage(directory,"legacy-order")) {
            assertThat(reopened.getPendingOutbox()).extracting(OutboxItem::clientMessageId)
                    .containsExactly("legacy-early","legacy-tied","legacy-late","new-wake");
            assertThat(reopened.getPendingOutbox()).extracting(OutboxItem::retryCount).containsExactly(1,2,0,0);
        }
    }

    @Test
    void testMissingEstablishedQueueOrderFailsClosedOnReadAndReopen(@TempDir Path directory) throws Exception {
        Path path;
        try (SqliteClientStorage db = new SqliteClientStorage(directory,"missing-order")) {
            path = db.databasePath();
            db.enqueueOutbox(new OutboxItem("retained",CommandType.SEND_MESSAGE,UUID.randomUUID(),new byte[]{7},1L,0));
            try (var raw = DriverManager.getConnection("jdbc:sqlite:" + path);
                 var stmt = raw.createStatement()) {
                stmt.execute("DELETE FROM outbox_enqueue_order WHERE client_message_id='retained'");
            }
            assertThatThrownBy(db::getPendingOutbox).isInstanceOf(SQLException.class)
                    .hasMessageContaining("durable enqueue order");
        }
        assertThatThrownBy(() -> new SqliteClientStorage(directory,"missing-order"))
                .isInstanceOf(SQLException.class).hasMessageContaining("durable enqueue order");
        try (var raw = DriverManager.getConnection("jdbc:sqlite:" + path);
             var stmt = raw.createStatement();
             var rs = stmt.executeQuery("SELECT payload FROM outbox WHERE client_message_id='retained'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBytes(1)).isEqualTo(new byte[]{7});
        }
    }

    @Test
    void receiveCommitIsAtomicAndCannotReassignMessageOrConversationSequence() throws Exception {
        UUID conv=UUID.randomUUID(), other=UUID.randomUUID(), id=UUID.randomUUID();
        for (UUID c:List.of(conv,other))
            storage.saveConversation(new StoredConversation(c,ConversationType.GROUP,"fixture",1L,0L,0));
        var incoming=new StoredMessage(id,conv,"sender",7L,"original",2L,MessageDeliveryStatus.DELIVERED,null,null,0L);
        String db="jdbc:sqlite:"+storage.databasePath().toAbsolutePath();
        try (var conn=DriverManager.getConnection(db); var stmt=conn.createStatement()) {
            stmt.execute("CREATE TRIGGER reject_cursor BEFORE UPDATE OF last_seq ON conversations "
                    +"BEGIN SELECT RAISE(ABORT, 'forced cursor failure'); END");
        }
        assertThatThrownBy(() -> storage.acceptIncomingMessage(incoming)).isInstanceOf(SQLException.class);
        assertThat(storage.getMessages(conv,10,0)).isEmpty();
        assertThat(storage.getConversation(conv).orElseThrow().lastSeq()).isZero();
        try (var conn=DriverManager.getConnection(db); var stmt=conn.createStatement()) {
            stmt.execute("DROP TRIGGER reject_cursor");
        }
        storage.acceptIncomingMessage(incoming);
        storage.updateMessageStatus(id,MessageDeliveryStatus.READ);
        storage.acceptIncomingMessage(incoming);
        assertThat(storage.getMessages(conv,10,0)).singleElement().satisfies(row ->
                assertThat(row.status()).isEqualTo(MessageDeliveryStatus.READ));
        for (var conflict : List.of(
                new StoredMessage(id,other,"sender",8L,"original",2L,MessageDeliveryStatus.DELIVERED,null,null,0L),
                new StoredMessage(id,conv,"other",8L,"original",2L,MessageDeliveryStatus.DELIVERED,null,null,0L),
                new StoredMessage(id,conv,"sender",7L,"changed",2L,MessageDeliveryStatus.DELIVERED,null,null,0L),
                new StoredMessage(id,conv,"sender",8L,"original",2L,MessageDeliveryStatus.DELIVERED,null,null,0L),
                new StoredMessage(UUID.randomUUID(),conv,"sender",7L,"original",2L,MessageDeliveryStatus.DELIVERED,null,null,0L))) {
            assertThatThrownBy(() -> storage.acceptIncomingMessage(conflict)).isInstanceOf(SQLException.class);
        }
        assertThat(storage.getConversation(conv).orElseThrow().lastSeq()).isEqualTo(7L);
        assertThat(storage.getConversation(other).orElseThrow().lastSeq()).isZero();
        assertThat(storage.getMessages(conv,10,0)).singleElement().satisfies(row -> {
            assertThat(row.content()).isEqualTo("original");
            assertThat(row.status()).isEqualTo(MessageDeliveryStatus.READ);
        });
        assertThat(storage.getMessages(other,10,0)).isEmpty();
    }

    @Test
    void mutationProjectionKeepsReceiptIdentityAndRejectsConflictsAtomically() throws Exception {
        UUID conv=UUID.randomUUID(), foreign=UUID.randomUUID(), id=UUID.randomUUID();
        UUID firstEdit=UUID.randomUUID();
        for (UUID c:List.of(conv,foreign))
            storage.saveConversation(new StoredConversation(c,ConversationType.GROUP,"fixture",1L,0L,0));
        var send=new SendMessageCommand(UUID.randomUUID(),1L,"sender","device","late-receipt",id,conv,"original",null);
        var item=outbox(send);
        storage.persistPendingMessage(pending(send),item);
        storage.acceptIncomingMessage(new StoredMessage(id,conv,"sender",7L,"original",1L,
                MessageDeliveryStatus.DELIVERED,null,null,0L));
        storage.acceptIncomingMutation(conv,id,8L,firstEdit,"sender",2L,false,"first edit");
        storage.acceptIncomingMutation(conv,id,8L,firstEdit,"sender",2L,false,"first edit");
        assertThatThrownBy(() -> storage.acceptIncomingMutation(conv,id,8L,firstEdit,"sender",2L,false,"forged"))
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> storage.acceptIncomingMutation(foreign,id,9L,UUID.randomUUID(),"sender",3L,false,"foreign"))
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> storage.acceptIncomingMutation(conv,id,9L,UUID.randomUUID(),"stranger",3L,false,"foreign actor"))
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> storage.acceptIncomingMutation(conv,UUID.randomUUID(),9L,UUID.randomUUID(),"sender",3L,false,"unseen"))
                .isInstanceOf(SQLException.class);
        assertThat(storage.getMessages(conv,10,0).getFirst().content()).isEqualTo("first edit");
        assertThat(storage.getConversation(conv).orElseThrow().lastSeq()).isEqualTo(8L);
        assertThat(storage.settleQueuedMessage(item,CommandResultPayload.success(7L,1L,
                id.toString().getBytes(StandardCharsets.UTF_8)))).isTrue();
        assertThat(storage.getPendingOutbox()).isEmpty();
        assertThat(storage.getMessages(conv,10,0).getFirst().content()).isEqualTo("first edit");
        try (var conn=DriverManager.getConnection("jdbc:sqlite:"+storage.databasePath().toAbsolutePath());
             var stmt=conn.createStatement()) {
            stmt.execute("CREATE TRIGGER refuse_mutation_cursor BEFORE UPDATE OF last_seq ON conversations "
                    +"BEGIN SELECT RAISE(ABORT, 'fixture cursor failure'); END");
            assertThatThrownBy(() -> storage.acceptIncomingMutation(conv,id,9L,UUID.randomUUID(),"sender",3L,true,""))
                    .isInstanceOf(SQLException.class);
            assertThat(storage.getMessages(conv,10,0).getFirst().content()).isEqualTo("first edit");
            assertThat(storage.getConversation(conv).orElseThrow().lastSeq()).isEqualTo(8L);
            stmt.execute("DROP TRIGGER refuse_mutation_cursor");
        }
        UUID deletion=UUID.randomUUID();
        storage.acceptIncomingMutation(conv,id,9L,deletion,"owner",3L,true,"");
        storage.acceptIncomingMutation(conv,id,8L,firstEdit,"sender",2L,false,"first edit");
        assertThatThrownBy(() -> storage.acceptIncomingMutation(conv,id,10L,UUID.randomUUID(),"sender",4L,false,"resurrect"))
                .isInstanceOf(SQLException.class);
        assertThat(storage.getMessages(conv,10,0).getFirst().content()).isEqualTo("[Message deleted]");
        assertThat(storage.getConversation(conv).orElseThrow().lastSeq()).isEqualTo(9L);
        assertThat(storage.getConversation(foreign).orElseThrow().lastSeq()).isZero();

        UUID attached=UUID.randomUUID(), attachment=UUID.randomUUID();
        storage.acceptIncomingMessage(new StoredMessage(attached,conv,"sender",10L,"attachment",4L,
                MessageDeliveryStatus.DELIVERED,attachment,"fixture.txt",10L));
        storage.acceptIncomingMutation(conv,attached,11L,UUID.randomUUID(),"sender",5L,true,"");
        var tombstone=storage.getMessages(conv,10,0).getFirst();
        assertThat(tombstone.messageId()).isEqualTo(attached);
        assertThat(tombstone.attachmentId()).isNull();
        assertThat(tombstone.attachmentName()).isNull();
        assertThat(tombstone.attachmentSize()).isZero();
    }

    @Test
    void replyIdentityIsImmutableAcrossOutboxReceiptAndPresentation() throws Exception {
        UUID conv=UUID.randomUUID(), parent=UUID.randomUUID(), id=UUID.randomUUID();
        storage.saveConversation(new StoredConversation(conv,ConversationType.GROUP,"fixture",1L,0L,0));
        var send=new SendMessageCommand(UUID.randomUUID(),2L,"sender","device","reply-outbox",id,conv,"reply",null,parent);
        var item=outbox(send);
        storage.persistPendingMessage(pending(send),item);
        var row=storage.getMessages(conv,10,0).getFirst();
        assertThat(row.replyIdentityKnown()).isTrue();
        assertThat(row.replyToMessageId()).isEqualTo(parent);
        var delivery=new StoredMessage(id,conv,"sender",7L,"reply",2L,MessageDeliveryStatus.DELIVERED,null,null,0L);
        assertThatThrownBy(() -> storage.acceptIncomingMessage(delivery.withReplyIdentity(UUID.randomUUID())))
                .isInstanceOf(SQLException.class);
        assertThat(storage.getConversation(conv).orElseThrow().lastSeq()).isZero();
        storage.acceptIncomingMessage(delivery.withReplyIdentity(parent));
        storage.acceptIncomingMutation(conv,id,8L,UUID.randomUUID(),"sender",3L,false,"edited reply");
        assertThat(storage.settleQueuedMessage(item,CommandResultPayload.success(7L,2L,
                id.toString().getBytes(StandardCharsets.UTF_8)))).isTrue();
        assertThat(storage.getMessages(conv,10,0).getFirst().replyToMessageId()).isEqualTo(parent);
        assertThat(storage.getMessages(conv,10,0).getFirst().content()).isEqualTo("edited reply");
        assertThat(storage.getPendingOutbox()).isEmpty();

        UUID legacy=UUID.randomUUID();
        var unknown=new StoredMessage(legacy,conv,"sender",9L,"legacy",4L,MessageDeliveryStatus.READ,null,null,0L);
        storage.saveMessage(unknown);
        assertThat(storage.getMessages(conv,10,0).getFirst().replyIdentityKnown()).isFalse();
        var authoritative=new StoredMessage(legacy,conv,"sender",9L,"legacy",4L,MessageDeliveryStatus.DELIVERED,null,null,0L);
        storage.acceptIncomingMessage(authoritative.withReplyIdentity(null));
        var repaired=storage.getMessages(conv,10,0).getFirst();
        assertThat(repaired.replyIdentityKnown()).isTrue();
        assertThat(repaired.replyToMessageId()).isNull();
        assertThat(repaired.status()).isEqualTo(MessageDeliveryStatus.READ);
        assertThatThrownBy(() -> storage.acceptIncomingMessage(authoritative.withReplyIdentity(parent)))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void selectedSnapshotVersionsNeverBecomeDeliveryCursors() throws Exception {
        UUID conv=UUID.randomUUID(), id=UUID.randomUUID(), parent=UUID.randomUUID();
        storage.saveConversation(new StoredConversation(conv,ConversationType.GROUP,"fixture",1L,0L,0));
        storage.acceptIncomingMessage(new StoredMessage(id,conv,"sender",7L,"original",1L,
                MessageDeliveryStatus.DELIVERED,null,null,0L).withReplyIdentity(parent));
        var edit=new com.vibe.protocol.payload.ContentSnapshotPayload(conv,id,7L,12L,99L,"sender","sender",
                parent,2L,false,"selected edit");
        assertThat(storage.knowsContentParent(conv,id)).isTrue();
        storage.acceptContentSnapshot(edit);
        assertThat(storage.getMessages(conv,10,0).getFirst().content()).isEqualTo("selected edit");
        assertThat(storage.getConversation(conv).orElseThrow().lastSeq()).isEqualTo(7L);
        var forged=new com.vibe.protocol.payload.ContentSnapshotPayload(conv,id,7L,12L,99L,"sender","sender",
                UUID.randomUUID(),2L,false,"selected edit");
        assertThatThrownBy(() -> storage.acceptContentSnapshot(forged)).isInstanceOf(SQLException.class);
        var conflicting=new com.vibe.protocol.payload.ContentSnapshotPayload(conv,id,7L,12L,99L,"sender","sender",
                parent,2L,false,"conflict");
        assertThatThrownBy(() -> storage.acceptContentSnapshot(conflicting)).isInstanceOf(SQLException.class);
        storage.acceptIncomingMutation(conv,id,8L,UUID.randomUUID(),"sender",1L,false,"stale live edit");
        assertThat(storage.getMessages(conv,10,0).getFirst().content()).isEqualTo("selected edit");
        assertThat(storage.getConversation(conv).orElseThrow().lastSeq()).isEqualTo(8L);
        UUID actualEvent=UUID.randomUUID();
        storage.acceptIncomingMutation(conv,id,12L,actualEvent,"sender",2L,false,"selected edit");
        storage.acceptContentSnapshot(edit);
        assertThatThrownBy(() -> storage.acceptIncomingMutation(conv,id,12L,UUID.randomUUID(),"sender",2L,false,"selected edit"))
                .isInstanceOf(SQLException.class);
        assertThat(storage.getConversation(conv).orElseThrow().lastSeq()).isEqualTo(12L);
        var deletion=new com.vibe.protocol.payload.ContentSnapshotPayload(conv,id,7L,13L,99L,"sender","owner",
                parent,3L,true,"");
        storage.acceptContentSnapshot(deletion);
        storage.acceptContentSnapshot(edit);
        assertThat(storage.getMessages(conv,10,0).getFirst().content()).isEqualTo("[Message deleted]");
        assertThat(storage.getConversation(conv).orElseThrow().lastSeq()).isEqualTo(12L);
        assertThat(storage.getMessages(conv,10,0).getFirst().replyToMessageId()).isEqualTo(parent);
    }

    @Test
    void genuineLegacyMessageSchemaMigratesWithoutInventingReplyIdentity(@TempDir Path legacyDir) throws Exception {
        UUID conv=UUID.randomUUID(), message=UUID.randomUUID(), parent=UUID.randomUUID(), attachment=UUID.randomUUID();
        Path path=legacyDir.resolve("legacy.db");
        // Exact pre-reply SQLite table shape, created directly instead of
        // constructing an unknown row through the upgraded storage writer.
        try (var connection=DriverManager.getConnection("jdbc:sqlite:"+path.toAbsolutePath());
             var statement=connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE conversations (
                        conversation_id TEXT PRIMARY KEY, type TEXT NOT NULL, title TEXT NOT NULL,
                        created_at INTEGER NOT NULL, last_seq INTEGER NOT NULL DEFAULT 0,
                        unread_count INTEGER NOT NULL DEFAULT 0
                    )
                    """);
            statement.execute("""
                    CREATE TABLE messages (
                        message_id TEXT PRIMARY KEY, conversation_id TEXT NOT NULL, sender_id TEXT NOT NULL,
                        seq_number INTEGER NOT NULL, content TEXT NOT NULL, timestamp INTEGER NOT NULL,
                        status TEXT NOT NULL, attachment_id TEXT, attachment_name TEXT, attachment_size INTEGER,
                        FOREIGN KEY (conversation_id) REFERENCES conversations(conversation_id) ON DELETE CASCADE
                    )
                    """);
            try (var cs=connection.prepareStatement("INSERT INTO conversations VALUES (?,?,?,?,?,?)")) {
                cs.setString(1,conv.toString()); cs.setString(2,"GROUP"); cs.setString(3,"legacy");
                cs.setLong(4,1L); cs.setLong(5,9L); cs.setInt(6,2); cs.executeUpdate();
            }
            try (var ms=connection.prepareStatement("INSERT INTO messages VALUES (?,?,?,?,?,?,?,?,?,?)")) {
                ms.setString(1,message.toString()); ms.setString(2,conv.toString()); ms.setString(3,"sender");
                ms.setLong(4,7L); ms.setString(5,"original"); ms.setLong(6,2L); ms.setString(7,"READ");
                ms.setString(8,attachment.toString()); ms.setString(9,"fixture.txt"); ms.setLong(10,5L);
                ms.executeUpdate();
            }
        }
        var snapshot=new com.vibe.protocol.payload.ContentSnapshotPayload(conv,message,7L,12L,20L,
                "sender","sender",parent,3L,false,"edited");
        try (var migrated=new SqliteClientStorage(legacyDir,"legacy")) {
            assertThat(migrated.getMessages(conv,10,0)).singleElement().satisfies(row -> {
                assertThat(row.content()).isEqualTo("original");
                assertThat(row.status()).isEqualTo(MessageDeliveryStatus.READ);
                assertThat(row.replyIdentityKnown()).isFalse();
                assertThat(row.replyToMessageId()).isNull();
                assertThat(row.attachmentId()).isEqualTo(attachment);
                assertThat(row.attachmentSize()).isEqualTo(5L);
            });
            assertThat(migrated.knowsContentParent(conv,message)).isFalse();
            assertThatThrownBy(() -> migrated.acceptContentSnapshot(snapshot)).isInstanceOf(SQLException.class);
            assertThat(migrated.getConversation(conv).orElseThrow().lastSeq()).isEqualTo(9L);
            migrated.acceptIncomingMessage(new StoredMessage(message,conv,"sender",7L,"original",2L,
                    MessageDeliveryStatus.DELIVERED,attachment,"fixture.txt",5L).withReplyIdentity(parent));
            assertThat(migrated.knowsContentParent(conv,message)).isTrue();
            migrated.acceptContentSnapshot(snapshot);
        }
        try (var reopened=new SqliteClientStorage(legacyDir,"legacy")) {
            assertThat(reopened.getMessages(conv,10,0)).singleElement().satisfies(row -> {
                assertThat(row.content()).isEqualTo("edited");
                assertThat(row.status()).isEqualTo(MessageDeliveryStatus.READ);
                assertThat(row.replyIdentityKnown()).isTrue();
                assertThat(row.replyToMessageId()).isEqualTo(parent);
                assertThat(row.attachmentId()).isEqualTo(attachment);
            });
            assertThat(reopened.getConversation(conv).orElseThrow().lastSeq()).isEqualTo(9L);
            assertThat(reopened.getConversation(conv).orElseThrow().unreadCount()).isEqualTo(2);
        }
    }
}
