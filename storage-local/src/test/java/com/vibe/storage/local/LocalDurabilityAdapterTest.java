package com.vibe.storage.local;

import com.vibe.domain.command.CreateConversationCommand;
import com.vibe.domain.command.RegisterUserCommand;
import com.vibe.domain.command.SendMessageCommand;
import com.vibe.domain.entity.ConversationType;
import com.vibe.domain.entity.Message;
import com.vibe.domain.state.CommandExecutionResult;
import com.vibe.domain.state.DomainStateMachine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class LocalDurabilityAdapterTest {

    @Test
    void testEndToEndDurabilitySnapshotAndReplay(@TempDir Path tempDir) throws Exception {
        DomainStateMachine sm1 = new DomainStateMachine();
        LocalDurabilityAdapter adapter1 = new LocalDurabilityAdapter(tempDir, sm1, 1024L, 1L, 10);
        adapter1.start();

        // 1. Register Alice and Bob
        RegisterUserCommand regAlice = new RegisterUserCommand(
                UUID.randomUUID(), 1000L, "u-alice", "d1", "c1",
                "alice", "hashA", "Alice", "Bio A", "a.png"
        );
        RegisterUserCommand regBob = new RegisterUserCommand(
                UUID.randomUUID(), 1001L, "u-bob", "d1", "c2",
                "bob", "hashB", "Bob", "Bio B", "b.png"
        );
        adapter1.executeCommand(regAlice, true).get(5, TimeUnit.SECONDS);
        adapter1.executeCommand(regBob, true).get(5, TimeUnit.SECONDS);

        // 2. Create conversation
        UUID convId = UUID.randomUUID();
        CreateConversationCommand createConv = new CreateConversationCommand(
                UUID.randomUUID(), 1002L, "u-alice", "d1", "c3",
                convId, ConversationType.DIRECT, "Direct", List.of("u-alice", "u-bob")
        );
        adapter1.executeCommand(createConv, true).get(5, TimeUnit.SECONDS);

        // 3. Send message 1
        SendMessageCommand msg1 = new SendMessageCommand(
                UUID.randomUUID(), 1003L, "u-alice", "d1", "c4",
                UUID.randomUUID(), convId, "Hello Bob", null
        );
        CommandExecutionResult res1 = adapter1.executeCommand(msg1, true).get(5, TimeUnit.SECONDS);
        assertThat(res1.assignedSeq()).isEqualTo(1L);

        // Snapshot a reply edge as well as its parent.
        SendMessageCommand snapReply = new SendMessageCommand(
                UUID.randomUUID(), 1004L, "u-bob", "d1", "c-reply",
                UUID.randomUUID(), convId, "Snapshot reply", null, msg1.messageId());
        assertThat(adapter1.executeCommand(snapReply, true).get(5, TimeUnit.SECONDS).assignedSeq())
                .isEqualTo(2L);

        // 4. Take Snapshot at this point
        Path snapPath = adapter1.takeSnapshot();
        assertThat(snapPath).exists();

        // 5. Send message 2 after snapshot (stored only in WAL uncheckpointed)
        SendMessageCommand msg2 = new SendMessageCommand(
                UUID.randomUUID(), 1004L, "u-bob", "d1", "c5",
                UUID.randomUUID(), convId, "Hello Alice, received!", null, snapReply.messageId()
        );
        CommandExecutionResult res2 = adapter1.executeCommand(msg2, true).get(5, TimeUnit.SECONDS);
        assertThat(res2.assignedSeq()).isEqualTo(3L);

        // 6. Graceful shutdown
        adapter1.close();

        // 7. Restart new server instance against same data directory
        DomainStateMachine sm2 = new DomainStateMachine();
        LocalDurabilityAdapter adapter2 = new LocalDurabilityAdapter(tempDir, sm2, 1024L, 1L, 10);
        adapter2.start();

        // 8. Verify restored state
        assertThat(sm2.getUserById("u-alice")).isNotNull();
        assertThat(sm2.getUserById("u-bob")).isNotNull();
        assertThat(sm2.getConversation(convId)).isNotNull();

        List<Message> msgs = sm2.getMessages(convId, 1L, 10);
        assertThat(msgs).hasSize(3);
        assertThat(msgs.get(0).content()).isEqualTo("Hello Bob");
        assertThat(msgs.get(0).seq()).isEqualTo(1L);
        assertThat(msgs.get(0).messageId()).isEqualTo(msg1.messageId());
        assertThat(msgs.get(0).replyToMessageId()).isNull();
        assertThat(msgs.get(1).content()).isEqualTo("Snapshot reply");
        assertThat(msgs.get(1).seq()).isEqualTo(2L);
        assertThat(msgs.get(1).messageId()).isEqualTo(snapReply.messageId());
        assertThat(msgs.get(1).replyToMessageId()).isEqualTo(msg1.messageId());
        assertThat(msgs.get(2).content()).isEqualTo("Hello Alice, received!");
        assertThat(msgs.get(2).seq()).isEqualTo(3L);
        assertThat(msgs.get(2).messageId()).isEqualTo(msg2.messageId());
        assertThat(msgs.get(2).replyToMessageId()).isEqualTo(snapReply.messageId());

        adapter2.close();
    }

    @Test
    void historicalMembershipLogAndStrictNewRecordsRecoverWithoutReinterpretation(@TempDir Path tempDir) throws Exception {
        // Construct a real legacy WAL file from the unchanged public command
        // layout (before role-policy markers existed); no snapshot shortcut.
        var conv = UUID.randomUUID();
        var create = new CreateConversationCommand(UUID.randomUUID(), 1L, "owner", "dev",
                "create", conv, ConversationType.GROUP, "Roles", List.of("owner","admin"));
        var basic = new com.vibe.domain.command.AddMemberCommand(UUID.randomUUID(), 2L, "owner", "dev",
                "grant", conv, "admin", com.vibe.domain.entity.MemberRole.ADMIN);
        var historical = new com.vibe.domain.command.AddMemberCommand(UUID.randomUUID(), 3L, "admin", "dev",
                "historical", conv, "legacy-owner", com.vibe.domain.entity.MemberRole.OWNER);
        Path walDir = java.nio.file.Files.createDirectories(tempDir.resolve("wal"));
        try (var segment = WalSegment.createNew(walDir.resolve("segment-00000001.wal"), 1L, 1L)) {
            long index = 1;
            for (var command : List.<com.vibe.domain.command.DomainCommand>of(create, basic, historical)) {
                var bytes = com.vibe.domain.command.DomainCommandCodec.encode(command);
                byte[] payload = new byte[bytes.remaining()];
                bytes.get(payload);
                segment.append(WalRecord.create(WalRecordType.COMMAND, index++, payload));
            }
            segment.force(true);
        }
        var live = new DomainStateMachine();
        var fresh = new com.vibe.domain.command.AddMemberCommand(UUID.randomUUID(), 4L, "admin", "dev",
                "new", conv, "new-owner", com.vibe.domain.entity.MemberRole.OWNER);
        var valid = new com.vibe.domain.command.AddMemberCommand(UUID.randomUUID(), 5L, "admin", "dev",
                "valid", conv, "member", com.vibe.domain.entity.MemberRole.MEMBER);
        try (var adapter = new LocalDurabilityAdapter(tempDir, live, 1024*1024L, 1L, 10)) {
            adapter.start();
            assertThat(live.getConversation(conv).getMember("legacy-owner").role())
                    .isEqualTo(com.vibe.domain.entity.MemberRole.OWNER);
            var replay = adapter.executeCommand(historical, true).get(5, TimeUnit.SECONDS);
            assertThat(replay.isSuccess()).isTrue();
            assertThat(replay.assignedSeq()).isEqualTo(2L);
            assertThat(replay.event()).isNull();
            // Even a decoded historical object submitted as a new command is
            // normalized before append and live apply.
            var oldShape = com.vibe.domain.command.DomainCommandCodec.decodeDurable(fresh.encode());
            var rejected = adapter.executeCommand(oldShape, true).get(5, TimeUnit.SECONDS);
            assertThat(rejected.errorCode()).isEqualTo(com.vibe.protocol.ErrorCode.AUTH_FORBIDDEN);
            assertThat(adapter.executeCommand(valid, true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(3L);
            assertThat(live.getConversation(conv).getMember("new-owner")).isNull();
        }
        var recovered = new DomainStateMachine();
        try (var adapter = new LocalDurabilityAdapter(tempDir, recovered, 1024*1024L, 1L, 10)) {
            adapter.start();
            var group = recovered.getConversation(conv);
            var expected = live.getConversation(conv);
            assertThat(group.members().keySet()).isEqualTo(expected.members().keySet());
            for (String member : expected.members().keySet()) {
                var wanted = expected.getMember(member);
                var actual = group.getMember(member);
                assertThat(actual.role()).isEqualTo(wanted.role());
                assertThat(actual.joinedSeq()).isEqualTo(wanted.joinedSeq());
                assertThat(actual.lastDeliveredSeq()).isEqualTo(wanted.lastDeliveredSeq());
                assertThat(actual.lastReadSeq()).isEqualTo(wanted.lastReadSeq());
            }
            assertThat(group.currentSeq()).isEqualTo(expected.currentSeq());
            assertThat(recovered.getConversation(conv).getMember("new-owner")).isNull();
            assertThat(adapter.executeCommand(valid, true).get(5, TimeUnit.SECONDS).assignedSeq()).isEqualTo(3L);
            assertThat(recovered.getConversation(conv).currentSeq()).isEqualTo(3L);
        }
    }
}
