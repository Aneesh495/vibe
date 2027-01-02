package com.vibe.domain;

import com.vibe.domain.auth.PasswordHasher;
import com.vibe.domain.auth.TokenManager;
import com.vibe.domain.command.*;
import com.vibe.domain.entity.ConversationType;
import com.vibe.domain.entity.User;
import com.vibe.domain.state.CommandExecutionResult;
import com.vibe.domain.state.DomainStateMachine;
import com.vibe.protocol.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DomainStateMachineTest {

    private DomainStateMachine stateMachine;
    private PasswordHasher passwordHasher;
    private TokenManager tokenManager;

    @BeforeEach
    void setUp() {
        stateMachine = new DomainStateMachine();
        passwordHasher = PasswordHasher.fastForTests();
        tokenManager = TokenManager.createRandom();
    }

    @Test
    void testUserRegistrationAndDuplicateRejection() {
        String passHash = passwordHasher.hash("pass123");
        RegisterUserCommand cmd1 = new RegisterUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(), "user-1", "device-1", "c1",
                "Alice", passHash, "Alice Walker", "Engineer", "alice.png"
        );

        CommandExecutionResult res1 = stateMachine.apply(cmd1);
        assertThat(res1.isSuccess()).isTrue();

        User user = stateMachine.getUserById("user-1");
        assertThat(user).isNotNull();
        assertThat(user.username()).isEqualTo("Alice");
        assertThat(passwordHasher.verify("pass123", user.passwordHash())).isTrue();

        // Duplicate registration with same username (case-insensitive)
        RegisterUserCommand cmd2 = new RegisterUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(), "user-2", "device-2", "c2",
                "alice", passHash, "Alice 2", "", ""
        );
        CommandExecutionResult res2 = stateMachine.apply(cmd2);
        assertThat(res2.isSuccess()).isFalse();
        assertThat(res2.errorCode()).isEqualTo(ErrorCode.DOMAIN_USER_ALREADY_EXISTS);
    }

    @Test
    void testTokenManagerLifecycle() {
        String token = tokenManager.generateToken("user-1", "device-1", 10_000L);
        TokenManager.TokenValidationResult val = tokenManager.validateToken(token);

        assertThat(val.isValid()).isTrue();
        assertThat(val.userId()).isEqualTo("user-1");
        assertThat(val.deviceId()).isEqualTo("device-1");

        // Expired token
        String expiredToken = tokenManager.generateToken("user-1", "device-1", -1000L);
        TokenManager.TokenValidationResult expVal = tokenManager.validateToken(expiredToken);
        assertThat(expVal.isValid()).isFalse();
        assertThat(expVal.isExpired()).isTrue();
    }

    @Test
    void testMonotonicSequenceAndIdempotency() {
        registerTestUser("alice", "user-alice");
        registerTestUser("bob", "user-bob");

        UUID convId = UUID.randomUUID();
        CreateConversationCommand createCmd = new CreateConversationCommand(
                UUID.randomUUID(), System.currentTimeMillis(), "user-alice", "dev-1", "cmd-create",
                convId, ConversationType.DIRECT, "Direct", List.of("user-alice", "user-bob")
        );
        CommandExecutionResult createRes = stateMachine.apply(createCmd);
        assertThat(createRes.isSuccess()).isTrue();

        // Send Message 1
        UUID msgId1 = UUID.randomUUID();
        SendMessageCommand send1 = new SendMessageCommand(
                UUID.randomUUID(), System.currentTimeMillis(), "user-alice", "dev-1", "msg-client-1",
                msgId1, convId, "First Message", null
        );
        CommandExecutionResult res1 = stateMachine.apply(send1);
        assertThat(res1.isSuccess()).isTrue();
        assertThat(res1.assignedSeq()).isEqualTo(1L);

        // Send Message 2
        UUID msgId2 = UUID.randomUUID();
        SendMessageCommand send2 = new SendMessageCommand(
                UUID.randomUUID(), System.currentTimeMillis(), "user-bob", "dev-2", "msg-client-2",
                msgId2, convId, "Second Message", null
        );
        CommandExecutionResult res2 = stateMachine.apply(send2);
        assertThat(res2.isSuccess()).isTrue();
        assertThat(res2.assignedSeq()).isEqualTo(2L);

        // Idempotent retry of Message 1 (same clientMessageId and same content)
        CommandExecutionResult res1Retry = stateMachine.apply(send1);
        assertThat(res1Retry.isSuccess()).isTrue();
        assertThat(res1Retry.assignedSeq()).isEqualTo(1L); // returns original sequence number!

        // Idempotency conflict: same clientMessageId with different content
        SendMessageCommand send1Conflict = new SendMessageCommand(
                UUID.randomUUID(), System.currentTimeMillis(), "user-alice", "dev-1", "msg-client-1",
                UUID.randomUUID(), convId, "Tampered Message Content", null
        );
        CommandExecutionResult resConflict = stateMachine.apply(send1Conflict);
        assertThat(resConflict.isSuccess()).isFalse();
        assertThat(resConflict.errorCode()).isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
    }

    @Test
    void testBlockEnforcementPreventsDirectMessaging() {
        registerTestUser("carol", "user-carol");
        registerTestUser("dave", "user-dave");

        // Carol blocks Dave
        BlockUserCommand blockCmd = new BlockUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(), "user-carol", "dev-1", "blk-1", "user-dave"
        );
        stateMachine.apply(blockCmd);

        // Attempting to create direct conversation with blocked user fails
        UUID convId = UUID.randomUUID();
        CreateConversationCommand createCmd = new CreateConversationCommand(
                UUID.randomUUID(), System.currentTimeMillis(), "user-dave", "dev-2", "create-blocked",
                convId, ConversationType.DIRECT, "Direct", List.of("user-dave", "user-carol")
        );
        CommandExecutionResult res = stateMachine.apply(createCmd);
        assertThat(res.isSuccess()).isFalse();
        assertThat(res.errorCode()).isEqualTo(ErrorCode.DOMAIN_USER_BLOCKED);
    }

    @Test
    void testRecordedReceiptUpdatesAnExistingMember() {
        registerTestUser("receipt-user", "user-receipt");
        UUID conversation = UUID.randomUUID();
        assertThat(stateMachine.apply(new CreateConversationCommand(
                UUID.randomUUID(), 10L, "user-receipt", "dev-a", "create-group",
                conversation, ConversationType.GROUP, "Receipts", List.of("user-receipt"))).isSuccess()).isTrue();
        var message = stateMachine.apply(new SendMessageCommand(
                UUID.randomUUID(), 11L, "user-receipt", "dev-a", "message",
                UUID.randomUUID(), conversation, "A local sample message", null));
        assertThat(message.isSuccess()).isTrue();

        var receipt = new AcknowledgeReceiptCommand(
                UUID.randomUUID(), 12L, "user-receipt", "dev-a", "receipt",
                conversation, (byte) 2, message.assignedSeq());
        var saved = DomainCommandCodec.decode(receipt.encode());
        assertThat(stateMachine.apply(saved).isSuccess()).isTrue();
        assertThat(stateMachine.getConversation(conversation).getMember("user-receipt").lastReadSeq())
                .isEqualTo(message.assignedSeq());
    }


    @Test
    void replyTargetsMustBelongToConversationAndRemainImmutableAcrossReplay() {
        registerTestUser("reply-user", "user-reply");
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        for (UUID conv : List.of(first, second)) {
            assertThat(stateMachine.apply(new CreateConversationCommand(
                    UUID.randomUUID(), 10L, "user-reply", "device", "group-" + conv,
                    conv, ConversationType.GROUP, "Reply group", List.of("user-reply"))).isSuccess()).isTrue();
        }
        UUID parent = UUID.randomUUID(), sibling = UUID.randomUUID(), foreign = UUID.randomUUID();
        for (SendMessageCommand message : List.of(
                replyCommand("parent", parent, first, null),
                replyCommand("sibling", sibling, first, null),
                replyCommand("foreign", foreign, second, null))) {
            assertThat(stateMachine.apply(message).isSuccess()).isTrue();
        }

        var absent = stateMachine.apply(replyCommand("absent", UUID.randomUUID(), first, UUID.randomUUID()));
        assertThat(absent.errorCode()).isEqualTo(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND);
        var cross = stateMachine.apply(replyCommand("cross", UUID.randomUUID(), first, foreign));
        assertThat(cross.errorCode()).isEqualTo(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND);
        assertThat(stateMachine.getMessages(first, 1, 20)).hasSize(2);

        UUID replyId = UUID.randomUUID();
        SendMessageCommand valid = replyCommand("valid", replyId, first, parent);
        assertThat(stateMachine.apply(valid).assignedSeq()).isEqualTo(3);
        assertThat(stateMachine.apply(valid).assignedSeq()).isEqualTo(3);
        var regenerated = stateMachine.apply(replyCommand("valid", UUID.randomUUID(), first, parent));
        assertThat(regenerated.assignedSeq()).isEqualTo(3);
        assertThat(new String(regenerated.payload(), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(replyId.toString());
        assertThat(stateMachine.getMessages(first, 1, 20).get(2).replyToMessageId()).isEqualTo(parent);

        var changed = stateMachine.apply(replyCommand("valid", replyId, first, sibling));
        assertThat(changed.errorCode()).isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        var reused = stateMachine.apply(replyCommand("new-key", replyId, second, foreign));
        assertThat(reused.errorCode()).isEqualTo(ErrorCode.DOMAIN_INVALID_INPUT);
        assertThat(stateMachine.getMessages(second, 1, 20)).hasSize(1);

        var restored = new DomainStateMachine();
        restored.restoreFromSnapshot(stateMachine.createSnapshot());
        assertThat(restored.apply(valid).assignedSeq()).isEqualTo(3);
        assertThat(restored.apply(replyCommand("valid", replyId, first, null)).errorCode())
                .isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        assertThat(restored.getMessages(first, 1, 20)).hasSize(3);
    }


    @Test
    void crossConversationReplyDoesNotAllocateSequence() {
        registerTestUser("reply-user", "user-reply");
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        createReplyGroup(first); createReplyGroup(second);
        UUID foreign = UUID.randomUUID();
        assertThat(stateMachine.apply(replyCommand("foreign", foreign, second, null)).isSuccess()).isTrue();
        var cross = stateMachine.apply(replyCommand("cross", UUID.randomUUID(), first, foreign));
        assertThat(cross.errorCode()).isEqualTo(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND);
        assertThat(stateMachine.getMessages(first, 1, 20)).isEmpty();
        assertThat(stateMachine.apply(replyCommand("first", UUID.randomUUID(), first, null)).assignedSeq()).isEqualTo(1);
    }

    @Test
    void retryWithDifferentReplyTargetIsNotAnIdempotentReplay() {
        registerTestUser("reply-user", "user-reply");
        UUID conv = UUID.randomUUID();
        createReplyGroup(conv);
        UUID parent = UUID.randomUUID(), sibling = UUID.randomUUID(), reply = UUID.randomUUID();
        stateMachine.apply(replyCommand("parent", parent, conv, null));
        stateMachine.apply(replyCommand("sibling", sibling, conv, null));
        var original = replyCommand("reply", reply, conv, parent);
        assertThat(stateMachine.apply(original).assignedSeq()).isEqualTo(3);
        assertThat(stateMachine.apply(replyCommand("reply", reply, conv, sibling)).errorCode())
                .isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        assertThat(stateMachine.apply(original).assignedSeq()).isEqualTo(3);
        assertThat(stateMachine.getMessages(conv, 1, 20)).hasSize(3);
    }

    @Test
    void freshClientKeyCannotOverwriteExistingMessageIdentity() {
        registerTestUser("reply-user", "user-reply");
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        createReplyGroup(first); createReplyGroup(second);
        UUID message = UUID.randomUUID();
        stateMachine.apply(replyCommand("original", message, first, null));
        var reused = stateMachine.apply(replyCommand("new-key", message, second, null));
        assertThat(reused.errorCode()).isEqualTo(ErrorCode.DOMAIN_INVALID_INPUT);
        assertThat(stateMachine.getMessages(first, 1, 20)).hasSize(1);
        assertThat(stateMachine.getMessages(second, 1, 20)).isEmpty();
    }

    @Test
    void foreignReactionAddCannotMutateAnotherConversationOrConsumeSequence() {
        registerTestUser("reply-user", "user-reply");
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        createReplyGroup(first); createReplyGroup(second);
        UUID message = UUID.randomUUID();
        assertThat(stateMachine.apply(replyCommand("foreign", message, second, null)).isSuccess()).isTrue();
        var result = stateMachine.apply(new AddReactionCommand(UUID.randomUUID(), 12L,
                "user-reply", "device", "bad-add", message, first, "👍"));
        assertThat(result.errorCode()).isEqualTo(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND);
        assertThat(stateMachine.getConversation(first).currentSeq()).isZero();
        assertThat(stateMachine.getConversation(second).currentSeq()).isEqualTo(1);
        assertThat(stateMachine.getMessages(second, 1, 20).get(0).reactions()).isEmpty();
    }

    @Test
    void foreignReactionRemoveCannotMutateAnotherConversation() {
        registerTestUser("reply-user", "user-reply");
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        createReplyGroup(first); createReplyGroup(second);
        UUID message = UUID.randomUUID();
        stateMachine.apply(replyCommand("foreign", message, second, null));
        assertThat(stateMachine.apply(new AddReactionCommand(UUID.randomUUID(), 12L,
                "user-reply", "device", "valid-add", message, second, "👍")).isSuccess()).isTrue();
        var result = stateMachine.apply(new RemoveReactionCommand(UUID.randomUUID(), 13L,
                "user-reply", "device", "bad-remove", message, first, "👍"));
        assertThat(result.errorCode()).isEqualTo(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND);
        assertThat(stateMachine.getConversation(first).currentSeq()).isZero();
        assertThat(stateMachine.getConversation(second).currentSeq()).isEqualTo(2);
        assertThat(stateMachine.getMessages(second, 1, 20).get(0).reactions().get("👍"))
                .containsExactly("user-reply");
    }

    @Test
    void nonMemberCannotConsumeReactionRemovalSequence() {
        registerTestUser("reply-user", "user-reply");
        registerTestUser("outsider", "user-outsider");
        UUID conv = UUID.randomUUID(), message = UUID.randomUUID();
        createReplyGroup(conv);
        stateMachine.apply(replyCommand("parent", message, conv, null));
        var result = stateMachine.apply(new RemoveReactionCommand(UUID.randomUUID(), 12L,
                "user-outsider", "device", "outsider-remove", message, conv, "👍"));
        assertThat(result.errorCode()).isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER);
        assertThat(stateMachine.getConversation(conv).currentSeq()).isEqualTo(1);
    }

    @Test
    void reactionRemovalEmitsCanonicalEventOnceAndAdvancesSequenceOnce() {
        registerTestUser("reply-user", "user-reply");
        UUID conv = UUID.randomUUID(), message = UUID.randomUUID();
        createReplyGroup(conv);
        stateMachine.apply(replyCommand("parent", message, conv, null));
        var add = stateMachine.apply(new AddReactionCommand(UUID.randomUUID(), 12L,
                "user-reply", "device", "valid-add", message, conv, "👍"));
        assertThat(add.assignedSeq()).isEqualTo(2);
        var command = new RemoveReactionCommand(UUID.randomUUID(), 13L,
                "user-reply", "device", "valid-remove", message, conv, "👍");
        var remove = stateMachine.apply(command);
        assertThat(remove.assignedSeq()).isEqualTo(3);
        assertThat(remove.event()).isNotNull();
        assertThat(remove.event().eventType()).isEqualTo(
                com.vibe.protocol.payload.ConversationEventPayload.EVENT_REACTION_REMOVED);
        assertThat(remove.event().conversationId()).isEqualTo(conv);
        assertThat(remove.event().senderUserId()).isEqualTo("user-reply");
        var body = remove.event().encodePayload();
        assertThat(com.vibe.protocol.payload.PayloadCodecUtil.readUUID(body)).isEqualTo(message);
        assertThat(com.vibe.protocol.payload.PayloadCodecUtil.readString(body)).isEqualTo("👍");
        assertThat(body.hasRemaining()).isFalse();
        var replay = stateMachine.apply(command);
        assertThat(replay.assignedSeq()).isEqualTo(3);
        assertThat(replay.event()).isNull();
        assertThat(stateMachine.getMessages(conv, 1, 20).get(0).reactions()).isEmpty();
        assertThat(stateMachine.apply(replyCommand("next", UUID.randomUUID(), conv, null)).assignedSeq()).isEqualTo(4);
    }

    @Test
    void exactMessageContentCollisionCannotReplayCommittedIdentity() throws Exception {
        registerTestUser("reply-user", "user-reply");
        UUID conv = UUID.randomUUID(), message = UUID.randomUUID();
        createReplyGroup(conv);
        var original = new SendMessageCommand(UUID.randomUUID(), 11L, "user-reply", "device",
                "collision", message, conv, "Aa", null);
        var collision = new SendMessageCommand(UUID.randomUUID(), 12L, "user-reply", "device",
                "collision", UUID.randomUUID(), conv, "BB", null);
        assertThat(original.contentHash()).isEqualTo(collision.contentHash());
        assertThat(stateMachine.apply(original).assignedSeq()).isEqualTo(1);
        assertThat(stateMachine.apply(collision).errorCode()).isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        var exact = new SendMessageCommand(UUID.randomUUID(), 99L, "user-reply", "device",
                "collision", UUID.randomUUID(), conv, "Aa", null);
        assertThat(stateMachine.apply(exact).assignedSeq()).isEqualTo(1);
        assertThat(stateMachine.apply(new EditMessageCommand(UUID.randomUUID(), 20L, "user-reply", "device",
                "edit", message, conv, "edited content")).assignedSeq()).isEqualTo(2);
        var restored = new DomainStateMachine();
        restored.restore(com.vibe.domain.state.SnapshotCodec.deserialize(
                com.vibe.domain.state.SnapshotCodec.serialize(stateMachine)));
        assertThat(restored.apply(exact).assignedSeq()).isEqualTo(1);
        assertThat(restored.apply(collision).errorCode()).isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        assertThat(restored.getMessages(conv, 1, 10).get(0).content()).isEqualTo("edited content");
        assertThat(restored.getConversation(conv).currentSeq()).isEqualTo(2);
    }

    @Test
    void reactionVerbsCannotShareAnIdempotencyKey() {
        registerTestUser("reply-user", "user-reply");
        UUID conv = UUID.randomUUID(), message = UUID.randomUUID();
        createReplyGroup(conv);
        stateMachine.apply(replyCommand("parent", message, conv, null));
        var add = new AddReactionCommand(UUID.randomUUID(), 12L, "user-reply", "device",
                "same-key", message, conv, "👍");
        var remove = new RemoveReactionCommand(UUID.randomUUID(), 13L, "user-reply", "device",
                "same-key", message, conv, "👍");
        assertThat(add.contentHash()).isEqualTo(remove.contentHash());
        assertThat(stateMachine.apply(add).assignedSeq()).isEqualTo(2);
        assertThat(stateMachine.apply(remove).errorCode()).isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        assertThat(stateMachine.getMessages(conv, 1, 10).get(0).reactions().get("👍"))
                .containsExactly("user-reply");
        assertThat(stateMachine.getConversation(conv).currentSeq()).isEqualTo(2);
        assertThat(stateMachine.apply(new RemoveReactionCommand(UUID.randomUUID(), 14L, "user-reply", "device",
                "new-key", message, conv, "👍")).assignedSeq()).isEqualTo(3);
    }

    @Test
    void attachmentMetadataIsPartOfCommittedMessageIdentity() {
        registerTestUser("reply-user", "user-reply");
        UUID conv = UUID.randomUUID(), message = UUID.randomUUID(), attachment = UUID.randomUUID();
        createReplyGroup(conv);
        var first = new com.vibe.domain.entity.AttachmentInfo(attachment, "a.txt", "text/plain", 12, 17, true);
        var changed = new com.vibe.domain.entity.AttachmentInfo(attachment, "a.txt", "text/plain", 13, 17, true);
        var original = new SendMessageCommand(UUID.randomUUID(), 11L, "user-reply", "device",
                "attachment", message, conv, "file", first);
        var conflict = new SendMessageCommand(UUID.randomUUID(), 12L, "user-reply", "device",
                "attachment", UUID.randomUUID(), conv, "file", changed);
        assertThat(original.contentHash()).isEqualTo(conflict.contentHash());
        assertThat(stateMachine.apply(original).isSuccess()).isTrue();
        assertThat(stateMachine.apply(conflict).errorCode()).isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        assertThat(stateMachine.getMessages(conv, 1, 10).get(0).attachment()).isEqualTo(first);
    }

    @Test
    void historicalSnapshotWithoutSemanticReceiptFailsClosed() throws Exception {
        registerTestUser("reply-user", "user-reply");
        UUID conv = UUID.randomUUID(), message = UUID.randomUUID();
        createReplyGroup(conv);
        var original = replyCommand("legacy", message, conv, null);
        assertThat(stateMachine.apply(original).assignedSeq()).isEqualTo(1);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(stateMachine));
        for (var record : tree.get("idempotencyRecords")) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) record).remove("semanticFingerprint");
        }
        var restored = new DomainStateMachine();
        restored.restore(com.vibe.domain.state.SnapshotCodec.deserialize(mapper.writeValueAsBytes(tree)));
        assertThat(restored.apply(original).errorCode()).isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        assertThat(restored.getConversation(conv).currentSeq()).isEqualTo(1);
        assertThat(restored.getMessages(conv, 1, 10)).hasSize(1);
        assertThat(restored.apply(replyCommand("new", UUID.randomUUID(), conv, null)).assignedSeq()).isEqualTo(2);
    }


    @Test
    void socialVerbsCannotReplayAnotherOperationUnderSameKey() {
        registerTestUser("alice", "user-alice");
        registerTestUser("bob", "user-bob");
        var friend = new FriendUserCommand(UUID.randomUUID(), 20L,
                "user-alice", "dev", "social", "user-bob");
        var unfriend = new UnfriendUserCommand(UUID.randomUUID(), 21L,
                "user-alice", "dev", "social", "user-bob");
        assertThat(friend.contentHash()).isEqualTo(unfriend.contentHash());
        assertThat(stateMachine.apply(friend).isSuccess()).isTrue();
        assertThat(stateMachine.apply(unfriend).errorCode()).isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        assertThat(stateMachine.socialGraph().isFriend("user-alice", "user-bob")).isTrue();
        assertThat(stateMachine.apply(new FriendUserCommand(UUID.randomUUID(), 99L,
                "user-alice", "dev", "social", "user-bob")).isSuccess()).isTrue();
    }

    @Test
    void collidingProfileTextCannotReplayAnotherUpdate() {
        registerTestUser("alice", "user-alice");
        var one = new UpdateProfileCommand(UUID.randomUUID(), 20L,
                "user-alice", "dev", "profile", "Aa", "", "");
        var other = new UpdateProfileCommand(UUID.randomUUID(), 21L,
                "user-alice", "dev", "profile", "BB", "", "");
        assertThat(one.contentHash()).isEqualTo(other.contentHash());
        assertThat(stateMachine.apply(one).isSuccess()).isTrue();
        assertThat(stateMachine.apply(other).errorCode()).isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        assertThat(stateMachine.getUserById("user-alice").displayName()).isEqualTo("Aa");
    }

    @Test
    void registrationRetryMustBindOriginalPasswordHash() {
        var one = new RegisterUserCommand(UUID.randomUUID(), 20L,
                "user-registered", "dev", "register", "register-user",
                passwordHasher.hash("first"), "User", "", "");
        var other = new RegisterUserCommand(UUID.randomUUID(), 21L,
                "user-registered", "dev", "register", "register-user",
                passwordHasher.hash("second"), "User", "", "");
        assertThat(one.contentHash()).isEqualTo(other.contentHash());
        assertThat(stateMachine.apply(one).isSuccess()).isTrue();
        assertThat(stateMachine.apply(other).errorCode()).isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        assertThat(stateMachine.getUserById("user-registered").passwordHash()).isEqualTo(one.passwordHash());
    }

    @Test
    void durableDigestNotProcessLocalHashOwnsRestoredReceipt() throws Exception {
        registerTestUser("reply-user", "user-reply");
        UUID conv = UUID.randomUUID(), message = UUID.randomUUID();
        createReplyGroup(conv);
        var original = replyCommand("diagnostic-hash", message, conv, null);
        assertThat(stateMachine.apply(original).assignedSeq()).isEqualTo(1);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(stateMachine));
        for (var rec : tree.get("idempotencyRecords")) {
            ((com.fasterxml.jackson.databind.node.ObjectNode)rec).put("contentHash", 123456789);
        }
        var restored = new DomainStateMachine();
        restored.restore(com.vibe.domain.state.SnapshotCodec.deserialize(mapper.writeValueAsBytes(tree)));
        assertThat(restored.apply(original).assignedSeq()).isEqualTo(1);
        assertThat(restored.getConversation(conv).currentSeq()).isEqualTo(1);
    }


    @Test
    void historicalProfileReceiptWithoutDigestCannotReplay() throws Exception {
        registerTestUser("alice", "user-alice");
        var profile = new UpdateProfileCommand(UUID.randomUUID(), 20L,
                "user-alice", "dev", "old-profile", "first", "", "");
        assertThat(stateMachine.apply(profile).isSuccess()).isTrue();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(stateMachine));
        for (var record : tree.get("idempotencyRecords")) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) record).remove("semanticFingerprint");
        }
        var restored = new DomainStateMachine();
        restored.restore(com.vibe.domain.state.SnapshotCodec.deserialize(mapper.writeValueAsBytes(tree)));
        assertThat(restored.apply(profile).errorCode()).isEqualTo(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT);
        assertThat(restored.getUserById("user-alice").displayName()).isEqualTo("first");
        assertThat(restored.apply(new UpdateProfileCommand(UUID.randomUUID(), 21L,
                "user-alice", "dev", "new-profile", "second", "", "")).isSuccess()).isTrue();
        assertThat(restored.getUserById("user-alice").displayName()).isEqualTo("second");
    }

    @Test
    void malformedDirectStringCannotAliasCanonicalReplacementByte() {
        registerTestUser("alice", "user-alice");
        String malformed = new String(new char[]{(char)0xd800});
        var bad = new UpdateProfileCommand(UUID.randomUUID(), 20L,
                "user-alice", "dev", "text-validity", malformed, "", "");
        assertThat(stateMachine.apply(bad).errorCode()).isEqualTo(ErrorCode.DOMAIN_INVALID_INPUT);
        var good = new UpdateProfileCommand(UUID.randomUUID(), 21L,
                "user-alice", "dev", "text-validity", "?", "", "");
        assertThat(stateMachine.apply(good).isSuccess()).isTrue();
        assertThat(stateMachine.getUserById("user-alice").displayName()).isEqualTo("?");
    }

    private void createReplyGroup(UUID conv) {
        assertThat(stateMachine.apply(new CreateConversationCommand(
                UUID.randomUUID(), 10L, "user-reply", "device", "create-" + conv,
                conv, ConversationType.GROUP, "Reply group", List.of("user-reply"))).isSuccess()).isTrue();
    }

    private SendMessageCommand replyCommand(String key, UUID id, UUID conversation, UUID target) {
        return new SendMessageCommand(UUID.randomUUID(), 11L, "user-reply", "device", key,
                id, conversation, "Reply fixture", null, target);
    }

    private void registerTestUser(String username, String userId) {
        stateMachine.apply(new RegisterUserCommand(
                UUID.randomUUID(), System.currentTimeMillis(), userId, "dev", "reg-" + userId,
                username, passwordHasher.hash("pass"), username, "", ""
        ));
    }

    @Test
    void formerAuthorCannotEmitEditOrDeleteAfterLeaving() {
        registerTestUser("alice", "user-alice");
        registerTestUser("bob", "user-bob");
        UUID conv=UUID.randomUUID(), message=UUID.randomUUID();
        assertThat(stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(),10L,
                "user-alice","dev","create-mutations",conv,ConversationType.GROUP,"Group",
                List.of("user-alice","user-bob"))).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new SendMessageCommand(UUID.randomUUID(),11L,
                "user-bob","dev","send-mutations",message,conv,"Original",null)).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new RemoveMemberCommand(UUID.randomUUID(),12L,
                "user-bob","dev","leave",conv,"user-bob")).isSuccess()).isTrue();
        long before=stateMachine.getConversation(conv).currentSeq();
        var edit=stateMachine.apply(new EditMessageCommand(UUID.randomUUID(),13L,
                "user-bob","dev","former-edit",message,conv,"Unauthorized"));
        var delete=stateMachine.apply(new DeleteMessageCommand(UUID.randomUUID(),14L,
                "user-bob","dev","former-delete",message,conv));
        assertThat(edit.errorCode()).isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER);
        assertThat(delete.errorCode()).isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER);
        assertThat(stateMachine.getConversation(conv).currentSeq()).isEqualTo(before);
        assertThat(stateMachine.getMessages(conv,1,10).get(0).content()).isEqualTo("Original");
    }

    @Test
    void deletionIsTerminalButOriginalReceiptRemainsIdempotent() {
        registerTestUser("alice", "user-alice");
        registerTestUser("bob", "user-bob");
        UUID conv=UUID.randomUUID(), message=UUID.randomUUID();
        assertThat(stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(),10L,
                "user-alice","dev","create-terminal",conv,ConversationType.GROUP,"Group",
                List.of("user-alice","user-bob"))).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new SendMessageCommand(UUID.randomUUID(),11L,
                "user-bob","dev","send-terminal",message,conv,"Initial",null)).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new EditMessageCommand(UUID.randomUUID(),12L,
                "user-bob","dev","valid-edit",message,conv,"Edited")).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new EditMessageCommand(UUID.randomUUID(),13L,
                "user-alice","dev","foreign-edit",message,conv,"Not author")).errorCode()).isEqualTo(ErrorCode.AUTH_FORBIDDEN);
        assertThat(stateMachine.apply(new AddReactionCommand(UUID.randomUUID(),13L,
                "user-bob","dev","prior-reaction",message,conv,"thumb")).isSuccess()).isTrue();
        var deletion=new DeleteMessageCommand(UUID.randomUUID(),14L,
                "user-alice","dev","owner-delete",message,conv);
        var receipt=stateMachine.apply(deletion);
        assertThat(receipt.isSuccess()).isTrue();
        long before=stateMachine.getConversation(conv).currentSeq();
        assertThat(stateMachine.apply(deletion).assignedSeq()).isEqualTo(receipt.assignedSeq());
        var lateEdit=stateMachine.apply(new EditMessageCommand(UUID.randomUUID(),15L,
                "user-bob","dev","late-edit",message,conv,"Do not resurrect"));
        var repeat=stateMachine.apply(new DeleteMessageCommand(UUID.randomUUID(),16L,
                "user-alice","dev","fresh-delete",message,conv));
        assertThat(lateEdit.errorCode()).isEqualTo(ErrorCode.DOMAIN_INVALID_INPUT);
        assertThat(repeat.errorCode()).isEqualTo(ErrorCode.DOMAIN_INVALID_INPUT);
        assertThat(stateMachine.getConversation(conv).currentSeq()).isEqualTo(before);
        var row=stateMachine.getMessages(conv,1,10).get(0);
        assertThat(row.isDeleted()).isTrue();
        assertThat(row.content()).isEqualTo("[Message deleted]");
        assertThat(row.reactions()).isEmpty();
        assertThat(stateMachine.reactionSnapshots(conv,"user-bob",List.of(message))).isEmpty();
        assertThat(stateMachine.apply(new AddReactionCommand(UUID.randomUUID(),17L,
                "user-bob","dev","late-reaction",message,conv,"thumb")).errorCode()).isEqualTo(ErrorCode.DOMAIN_INVALID_INPUT);
        assertThat(stateMachine.apply(new SendMessageCommand(UUID.randomUUID(),18L,
                "user-bob","dev","late-reply",UUID.randomUUID(),conv,"Reply",null,message)).errorCode())
                .isEqualTo(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND);
        assertThat(stateMachine.getConversation(conv).currentSeq()).isEqualTo(before);
    }

    @Test
    void snapshotRetainsCommittedMutationSequenceAndActorAcrossRestore() throws Exception {
        registerTestUser("alice", "user-alice");
        registerTestUser("bob", "user-bob");
        UUID conv = UUID.randomUUID(), message = UUID.randomUUID();
        assertThat(stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(), 10L,
                "user-alice", "dev", "create-version", conv, ConversationType.GROUP, "Group",
                List.of("user-alice", "user-bob"))).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), 100L,
                "user-bob", "dev", "send-version", message, conv, "Initial", null)).assignedSeq()).isEqualTo(1);
        var edit = new EditMessageCommand(UUID.randomUUID(), 90L,
                "user-bob", "dev", "edit-version", message, conv, "Edited");
        assertThat(stateMachine.apply(edit).assignedSeq()).isEqualTo(2);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var edited = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(stateMachine))
                .path("messages").get(0);
        assertThat(edited.path("seq").asLong()).isEqualTo(1);
        assertThat(edited.path("mutationSeq").asLong()).isEqualTo(2);
        assertThat(edited.path("mutationActorUserId").asText()).isEqualTo("user-bob");
        var restored = new DomainStateMachine();
        restored.restore(com.vibe.domain.state.SnapshotCodec.deserialize(
                com.vibe.domain.state.SnapshotCodec.serialize(stateMachine)));
        assertThat(restored.apply(edit).assignedSeq()).isEqualTo(2);
        assertThat(restored.apply(new AddReactionCommand(UUID.randomUUID(), 80L,
                "user-bob", "dev", "version-reaction", message, conv, "thumb")).assignedSeq()).isEqualTo(3);
        var deletion = new DeleteMessageCommand(UUID.randomUUID(), 70L,
                "user-alice", "dev", "delete-version", message, conv);
        assertThat(restored.apply(deletion).assignedSeq()).isEqualTo(4);
        var deleted = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(restored));
        var row = deleted.path("messages").get(0);
        assertThat(row.path("seq").asLong()).isEqualTo(1);
        assertThat(row.path("mutationSeq").asLong()).isEqualTo(4);
        assertThat(row.path("mutationActorUserId").asText()).isEqualTo("user-alice");
        assertThat(row.path("deleted").asBoolean()).isTrue();
        assertThat(row.path("editedAt").asLong()).isEqualTo(70);
        var again = new DomainStateMachine();
        again.restore(com.vibe.domain.state.SnapshotCodec.deserialize(mapper.writeValueAsBytes(deleted)));
        assertThat(again.apply(deletion).assignedSeq()).isEqualTo(4);
        assertThat(again.getConversation(conv).currentSeq()).isEqualTo(4);
        var after = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(again))
                .path("messages").get(0);
        assertThat(after.path("mutationSeq").asLong()).isEqualTo(4);
        assertThat(after.path("mutationActorUserId").asText()).isEqualTo("user-alice");
        // Historical snapshots cannot recover the actor or sequence from wall time or sender.
        ((com.fasterxml.jackson.databind.node.ObjectNode) row).remove(List.of("mutationSeq", "mutationActorUserId"));
        var legacy = new DomainStateMachine();
        legacy.restore(com.vibe.domain.state.SnapshotCodec.deserialize(mapper.writeValueAsBytes(deleted)));
        var unknown = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(legacy))
                .path("messages").get(0);
        assertThat(unknown.path("mutationSeq").asLong()).isZero();
        assertThat(unknown.path("mutationActorUserId").isNull()).isTrue();
        assertThat(unknown.path("deleted").asBoolean()).isTrue();
    }
    @Test
    void removingMissingMembersReturnsDeterministicErrorsWithoutAdvancingSequence() {
        registerTestUser("alice", "user-alice");
        registerTestUser("bob", "user-bob");
        registerTestUser("carol", "user-carol");
        UUID conv = UUID.randomUUID();
        assertThat(stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(), 1L,
                "user-alice", "dev", "create-removal", conv, ConversationType.GROUP,
                "Removal", List.of("user-alice", "user-bob"))).isSuccess()).isTrue();
        var conversation = stateMachine.getConversation(conv);
        long initial = conversation.currentSeq();
        var missing = new RemoveMemberCommand(UUID.randomUUID(), 2L,
                "user-alice", "dev", "absent-removal", conv, "user-carol");
        assertThat(stateMachine.apply(missing).errorCode()).isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER);
        assertThat(stateMachine.apply(missing).errorCode()).isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER);
        assertThat(conversation.currentSeq()).isEqualTo(initial);
        assertThat(stateMachine.apply(new RemoveMemberCommand(UUID.randomUUID(), 3L,
                "user-bob", "dev", "member-absent", conv, "user-carol"))
                .errorCode()).isEqualTo(ErrorCode.AUTH_FORBIDDEN);
        assertThat(stateMachine.apply(new RemoveMemberCommand(UUID.randomUUID(), 4L,
                "user-carol", "dev", "outsider-removal", conv, "user-bob"))
                .errorCode()).isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER);
        assertThat(conversation.currentSeq()).isEqualTo(initial);
        var removal = new RemoveMemberCommand(UUID.randomUUID(), 5L,
                "user-alice", "dev", "remove-bob", conv, "user-bob");
        assertThat(stateMachine.apply(removal).assignedSeq()).isEqualTo(initial + 1);
        assertThat(stateMachine.apply(removal).assignedSeq()).isEqualTo(initial + 1);
        assertThat(stateMachine.apply(new RemoveMemberCommand(UUID.randomUUID(), 6L,
                "user-alice", "dev", "remove-again", conv, "user-bob"))
                .errorCode()).isEqualTo(ErrorCode.DOMAIN_NOT_A_MEMBER);
        assertThat(conversation.currentSeq()).isEqualTo(initial + 1);
        assertThat(conversation.isMember("user-bob")).isFalse();
    }

    @Test
    void memberRoleUpdatesCannotGrantOrChangeEqualOrHigherAuthority() {
        // Each denial has an independent group; a failed authorization
        // must not update the membership, join epoch, or sequence.
        var denied = List.of(
                new String[]{"admin", "admin", "OWNER"},
                new String[]{"admin", "owner", "MEMBER"},
                new String[]{"admin", "peer", "MEMBER"},
                new String[]{"admin", "new", "ADMIN"},
                new String[]{"owner", "new", "OWNER"},
                new String[]{"owner", "owner", "MEMBER"},
                new String[]{"member", "new", "MEMBER"}
        );
        var failures = new java.util.ArrayList<String>();
        for (var attempt : denied) {
            var state = new DomainStateMachine();
            UUID conv = UUID.randomUUID();
            var create = new CreateConversationCommand(UUID.randomUUID(), 1L,
                    "owner", "dev", "create", conv, ConversationType.GROUP, "Roles",
                    List.of("owner", "admin", "peer", "member"));
            assertThat(state.apply(create).isSuccess()).isTrue();
            for (String admin : List.of("admin", "peer"))
                assertThat(state.apply(new AddMemberCommand(UUID.randomUUID(), 2L, "owner", "dev", "grant-"+admin,
                        conv, admin, com.vibe.domain.entity.MemberRole.ADMIN)).isSuccess()).isTrue();
            var group = state.getConversation(conv);
            var before = group.toSnapshot();
            var cmd = new AddMemberCommand(UUID.randomUUID(), 3L, attempt[0], "dev", "denied",
                    conv, attempt[1], com.vibe.domain.entity.MemberRole.valueOf(attempt[2]));
            var result = state.apply(cmd);
            if (result.isSuccess() || result.errorCode() != ErrorCode.AUTH_FORBIDDEN ||
                    result.event() != null || !group.toSnapshot().equals(before)) {
                failures.add(java.util.Arrays.toString(attempt));
            }
        }
        assertThat(failures).as("role hierarchy violations").isEmpty();

        var state = new DomainStateMachine();
        UUID conv = UUID.randomUUID();
        assertThat(state.apply(new CreateConversationCommand(UUID.randomUUID(), 1L,
                "owner", "dev", "create", conv, ConversationType.GROUP, "Roles", List.of("owner", "admin"))).isSuccess()).isTrue();
        var group = state.getConversation(conv);
        var originalJoin = group.getMember("admin").joinedSeq();
        var promote = new AddMemberCommand(UUID.randomUUID(), 2L, "owner", "dev", "promote",
                conv, "admin", com.vibe.domain.entity.MemberRole.ADMIN);
        var result = state.apply(promote);
        assertThat(result.isSuccess()).isTrue();
        assertThat(group.getMember("admin").joinedSeq()).isEqualTo(originalJoin);
        var repeat = state.apply(promote);
        assertThat(repeat.assignedSeq()).isEqualTo(result.assignedSeq());
        assertThat(repeat.event()).isNull();
        assertThat(state.apply(new AddMemberCommand(UUID.randomUUID(), 3L, "admin", "dev", "invite",
                conv, "new", com.vibe.domain.entity.MemberRole.MEMBER)).isSuccess()).isTrue();
        assertThat(group.getMember("new").role()).isEqualTo(com.vibe.domain.entity.MemberRole.MEMBER);
        assertThat(state.apply(new AddMemberCommand(UUID.randomUUID(), 4L, "owner", "dev", "demote",
                conv, "admin", com.vibe.domain.entity.MemberRole.MEMBER)).isSuccess()).isTrue();
        assertThat(group.getMember("admin").joinedSeq()).isEqualTo(originalJoin);
    }

    @Test
    void snapshotPreservesEverySparseSendPastFormerPageCeiling() throws Exception {
        final int total=100_001;
        UUID conv=new UUID(3L,1L), other=new UUID(3L,2L), parent=new UUID(4L,1L);
        long lastSend=2L*total-1L;
        var rows=new java.util.ArrayList<com.vibe.domain.entity.Message.MessageSnapshot>(total+1);
        for (int i=0;i<total;i++) {
            long seq=2L*i+1L; // sparse due to non-send events
            UUID id=new UUID(4L,i+1L);
            boolean last=i==total-1;
            rows.add(new com.vibe.domain.entity.Message.MessageSnapshot(id,conv,seq,"sender","client-"+i,
                    last?"edited tail":"m",1L,last?2L:0L,false,null,java.util.Map.of(),
                    last?parent:null,last?lastSend+1L:0L,last?"sender":null));
        }
        rows.add(new com.vibe.domain.entity.Message.MessageSnapshot(new UUID(5L,1L),other,1L,"sender",
                "other","other",1L,0L,false,null,java.util.Map.of()));
        var snapshot=new com.vibe.domain.state.SnapshotCodec.DomainSnapshot(17L,List.of(),
                List.of(new com.vibe.domain.entity.Conversation.ConversationSnapshot(conv,ConversationType.GROUP,
                                "long",1L,"sender",lastSend+1L,List.of()),
                        new com.vibe.domain.entity.Conversation.ConversationSnapshot(other,ConversationType.GROUP,
                                "other",1L,"sender",1L,List.of())),
                rows,null,List.of());
        stateMachine.restore(snapshot);
        assertThat(stateMachine.getMessages(conv,lastSend,1).size()).isEqualTo(1);
        var inMemory=stateMachine.createSnapshot();
        var encoded=com.vibe.domain.state.SnapshotCodec.deserialize(
                com.vibe.domain.state.SnapshotCodec.serialize(stateMachine));
        // Scalar size assertions avoid printing 100,000 message bodies if
        // an older implementation truncates either serialization entry point.
        assertThat(List.of(inMemory.messages().size(),encoded.messages().size()))
                .as("both snapshot entry points preserve all sends including the tail")
                .containsExactly(total+1,total+1);
        var restored=new DomainStateMachine();
        restored.restore(encoded);
        var tail=restored.getMessages(conv,lastSend,1);
        assertThat(tail.size()).isEqualTo(1);
        assertThat(tail.getFirst().messageId()).isEqualTo(new UUID(4L,total));
        assertThat(tail.getFirst().content()).isEqualTo("edited tail");
        assertThat(tail.getFirst().mutationSeq()).isEqualTo(lastSend+1L);
        assertThat(tail.getFirst().replyToMessageId()).isEqualTo(parent);
        assertThat(restored.getMessages(other,1L,1).getFirst().content()).isEqualTo("other");
        assertThat(restored.lastAppliedIndex()).isEqualTo(17L);
    }
    @Test
    void originalSendDigestSurvivesEditDeleteAndUnknownLegacyRestore() throws Exception {
        registerTestUser("reply-user", "user-reply");
        UUID conv = new UUID(0L, 0x123L), parent = new UUID(0L, 1L);
        UUID message = new UUID(0L, 2L), attachmentId = new UUID(0L, 42L);
        createReplyGroup(conv);
        assertThat(stateMachine.apply(replyCommand("parent", parent, conv, null)).assignedSeq()).isEqualTo(1);
        var attachment = new com.vibe.domain.entity.AttachmentInfo(
                attachmentId, "é.txt", "text/plain", 12L, -1, true);
        var original = new SendMessageCommand(UUID.randomUUID(), 11L, "user-reply", "device",
                "orig", message, conv, "Aa ☃", attachment, parent);
        assertThat(stateMachine.apply(original).assignedSeq()).isEqualTo(2);
        // Independent byte layout, not SendMessageCommand.encode() or the
        // fingerprint helper. The domain separator distinguishes this
        // digest from the device-bound idempotency receipt.
        var bytes = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.DataOutputStream(bytes)) {
            out.write("vibe-original-send-v1".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            out.writeByte(0);
            out.writeShort(0x0030);
            out.write(new byte[24]); // normalized command UUID and timestamp
            writeDigestText(out, "user-reply");
            writeDigestText(out, "");
            writeDigestText(out, "orig");
            out.write(new byte[16]); // normalized proposed message UUID
            out.writeLong(0L); out.writeLong(0x123L);
            writeDigestText(out, "Aa ☃");
            out.writeByte(1);
            out.writeLong(0L); out.writeLong(42L);
            writeDigestText(out, "é.txt");
            writeDigestText(out, "text/plain");
            out.writeLong(12L); out.writeInt(-1); out.writeByte(1);
            out.writeByte(1); out.writeLong(0L); out.writeLong(1L);
        }
        String expected = "v1:" + java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var sentRow = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(stateMachine))
                .path("messages").get(1);
        assertThat(sentRow.path("originalSendDigest").asText())
                .as("fresh authoritative send has canonical original digest").isEqualTo(expected);
        assertThat(stateMachine.apply(new EditMessageCommand(UUID.randomUUID(), 12L,
                "user-reply", "device", "edit-orig", message, conv, "changed")).assignedSeq()).isEqualTo(3);
        var edited = new DomainStateMachine();
        edited.restore(com.vibe.domain.state.SnapshotCodec.deserialize(
                com.vibe.domain.state.SnapshotCodec.serialize(stateMachine)));
        assertThat(edited.getMessages(conv, 1, 10).get(1).content()).isEqualTo("changed");
        var editedRow = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(edited))
                .path("messages").get(1);
        assertThat(editedRow.path("originalSendDigest").asText()).isEqualTo(expected);
        var replay = edited.visibleReplayMessages(conv, "user-reply", 1L, 20, true).get(1);
        assertThat(replay.originalSendDigest()).isEqualTo(expected);
        assertThat(replay.send().content()).isEqualTo("changed");
        assertThat(replay.mutation().mutationSeq()).isEqualTo(3);
        assertThat(edited.apply(new DeleteMessageCommand(UUID.randomUUID(), 13L,
                "user-reply", "device", "delete-orig", message, conv)).assignedSeq()).isEqualTo(4);
        var deleted = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(edited));
        var deletedRow = deleted.path("messages").get(1);
        assertThat(deletedRow.path("originalSendDigest").asText()).isEqualTo(expected);
        assertThat(deletedRow.path("content").asText()).isEqualTo("[Message deleted]");
        assertThat(deletedRow.path("attachment").isNull()).isTrue();
        var reopened = new DomainStateMachine();
        reopened.restore(com.vibe.domain.state.SnapshotCodec.deserialize(mapper.writeValueAsBytes(deleted)));
        assertThat(mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(reopened))
                .path("messages").get(1).path("originalSendDigest").asText()).isEqualTo(expected);
        assertThat(reopened.apply(original).assignedSeq()).isEqualTo(2);
        assertThat(reopened.getConversation(conv).currentSeq()).isEqualTo(4);

        // Old and malformed digest fields never acquire authority from
        // current content, even for a row that appears unmodified.
        ((com.fasterxml.jackson.databind.node.ObjectNode) deleted.path("messages").get(0))
                .remove("originalSendDigest");
        ((com.fasterxml.jackson.databind.node.ObjectNode) deletedRow).put("originalSendDigest", "v1:invalid");
        var legacy = new DomainStateMachine();
        legacy.restore(com.vibe.domain.state.SnapshotCodec.deserialize(mapper.writeValueAsBytes(deleted)));
        var legacyRows = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(legacy)).path("messages");
        assertThat(legacyRows.get(0).path("originalSendDigest").isNull()).isTrue();
        assertThat(legacyRows.get(1).path("originalSendDigest").isNull()).isTrue();
        assertThat(legacyRows.get(1).path("deleted").asBoolean()).isTrue();
        assertThat(legacy.visibleReplayMessages(conv, "user-reply", 1L, 20, true))
                .allSatisfy(row -> assertThat(row.originalSendDigest()).isNull());
    }

    private static void writeDigestText(java.io.DataOutputStream out, String value) throws java.io.IOException {
        byte[] encoded = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        out.writeShort(encoded.length);
        out.write(encoded);
    }

    @Test
    void originalSendDigestBindsSemanticFieldsNotRetryMetadata() {
        UUID conversation = UUID.randomUUID(), parent = UUID.randomUUID(), attachmentId = UUID.randomUUID();
        var attachment = new com.vibe.domain.entity.AttachmentInfo(attachmentId, "file", "text/plain", 15, -1, true);
        SendMessageCommand base = new SendMessageCommand(UUID.randomUUID(), 1L, "sender", "first",
                "client", UUID.randomUUID(), conversation, "Aa", attachment, parent);
        var equivalent = new SendMessageCommand(UUID.randomUUID(), 999L, "sender", "second",
                "client", UUID.randomUUID(), conversation, "Aa", attachment, parent);
        String identity = OriginalSendIdentity.digest(base);
        assertThat(OriginalSendIdentity.isCanonical(identity)).isTrue();
        assertThat(OriginalSendIdentity.digest(equivalent)).isEqualTo(identity);
        var changedAttachment = new com.vibe.domain.entity.AttachmentInfo(attachmentId, "file", "text/plain", 16, -1, true);
        var changedMime = new com.vibe.domain.entity.AttachmentInfo(attachmentId, "file", "text/html", 15, -1, true);
        var changedCRC = new com.vibe.domain.entity.AttachmentInfo(attachmentId, "file", "text/plain", 15, -2, true);
        var changedComplete = new com.vibe.domain.entity.AttachmentInfo(attachmentId, "file", "text/plain", 15, -1, false);
        for (var variant : List.of(
                new SendMessageCommand(UUID.randomUUID(), 1L, "sender", "first", "client", UUID.randomUUID(), conversation, "BB", attachment, parent),
                new SendMessageCommand(UUID.randomUUID(), 1L, "other", "first", "client", UUID.randomUUID(), conversation, "Aa", attachment, parent),
                new SendMessageCommand(UUID.randomUUID(), 1L, "sender", "first", "other", UUID.randomUUID(), conversation, "Aa", attachment, parent),
                new SendMessageCommand(UUID.randomUUID(), 1L, "sender", "first", "client", UUID.randomUUID(), UUID.randomUUID(), "Aa", attachment, parent),
                new SendMessageCommand(UUID.randomUUID(), 1L, "sender", "first", "client", UUID.randomUUID(), conversation, "Aa", attachment, null),
                new SendMessageCommand(UUID.randomUUID(), 1L, "sender", "first", "client", UUID.randomUUID(), conversation, "Aa", null, parent),
                new SendMessageCommand(UUID.randomUUID(), 1L, "sender", "first", "client", UUID.randomUUID(), conversation, "Aa", changedAttachment, parent),
                new SendMessageCommand(UUID.randomUUID(), 1L, "sender", "first", "client", UUID.randomUUID(), conversation, "Aa", changedMime, parent),
                new SendMessageCommand(UUID.randomUUID(), 1L, "sender", "first", "client", UUID.randomUUID(), conversation, "Aa", changedCRC, parent),
                new SendMessageCommand(UUID.randomUUID(), 1L, "sender", "first", "client", UUID.randomUUID(), conversation, "Aa", changedComplete, parent))) {
            assertThat(OriginalSendIdentity.digest(variant)).isNotEqualTo(identity);
        }
    }

}
