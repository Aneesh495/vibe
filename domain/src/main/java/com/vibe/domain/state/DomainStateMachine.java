package com.vibe.domain.state;

import com.vibe.domain.command.*;
import com.vibe.domain.entity.*;
import com.vibe.domain.event.*;
import com.vibe.domain.idempotency.IdempotencyKey;
import com.vibe.domain.idempotency.IdempotencyRecord;
import com.vibe.domain.idempotency.IdempotencyTracker;
import com.vibe.protocol.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Deterministic domain state machine.
 *
 * <p>Applied sequentially per authoritative log commit. Assigns strictly monotonic
 * per-conversation sequence numbers, enforces authorization and block rules,
 * maintains idempotency deduplication, and emits domain events for delivery fanout.
 */
public final class DomainStateMachine {

    private static final Logger log = LoggerFactory.getLogger(DomainStateMachine.class);

    private final Map<String, User> usersByUsername = new ConcurrentHashMap<>();
    private final Map<String, User> usersById = new ConcurrentHashMap<>();
    private final Map<UUID, Conversation> conversations = new ConcurrentHashMap<>();
    private final Map<UUID, NavigableMap<Long, Message>> conversationMessages = new ConcurrentHashMap<>();
    private final Map<UUID, Message> messagesById = new ConcurrentHashMap<>();

    private final SocialGraph socialGraph = new SocialGraph();
    private final IdempotencyTracker idempotencyTracker = new IdempotencyTracker();
    private final com.vibe.domain.search.ConversationSearchIndex searchIndex = new com.vibe.domain.search.ConversationSearchIndex();

    private final AtomicLong lastAppliedIndex = new AtomicLong(0L);

    public DomainStateMachine() {
    }

    public com.vibe.domain.search.ConversationSearchIndex searchIndex() {
        return searchIndex;
    }

    public long lastAppliedIndex() {
        return lastAppliedIndex.get();
    }

    public void setLastAppliedIndex(long index) {
        lastAppliedIndex.set(index);
    }

    /**
     * Applies a committed command to the state machine in authoritative log order.
     *
     * @param command committed domain command
     * @return CommandExecutionResult containing assigned sequence and emitted event
     */
    public synchronized CommandExecutionResult apply(DomainCommand command) {
        Objects.requireNonNull(command, "DomainCommand must not be null");

        // 1. Check idempotency deduplication cache
        IdempotencyKey key = new IdempotencyKey(
                command.callerUserId(), command.callerDeviceId(), command.clientMessageId()
        );
        final String semanticFingerprint;
        try {
            semanticFingerprint = key.isIdempotencyEnabled() ? semanticFingerprint(command) : null;
        } catch (IllegalArgumentException ex) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_INVALID_INPUT,
                    "Command cannot be encoded for semantic identity");
        }
        IdempotencyTracker.CheckResult check = idempotencyTracker.checkSemantic(key, semanticFingerprint);
        if (check.status() == IdempotencyTracker.Status.IDEMPOTENT_REPLAY) {
            IdempotencyRecord rec = check.record();
            // The historical content hash does not include the reply target.
            // Recover the original committed UUID from the durable receipt.
            // A retried caller may regenerate its proposed UUID: the server
            // contract still returns the original, never replaces it.
            if (command instanceof SendMessageCommand send) {
                Message existing = null;
                try {
                    UUID committedId = UUID.fromString(new String(rec.resultPayload(), StandardCharsets.UTF_8));
                    existing = messagesById.get(committedId);
                } catch (IllegalArgumentException ignored) {
                    // A missing or non-message receipt cannot establish identity.
                }
                if (existing == null ||
                        !existing.conversationId().equals(send.conversationId()) ||
                        !existing.senderUserId().equals(send.callerUserId()) ||
                        !existing.clientMessageId().equals(send.clientMessageId()) ||
                        existing.seq() != rec.assignedSeq() ||
                        !Objects.equals(existing.replyToMessageId(), send.replyToMessageId())) {
                    return CommandExecutionResult.failure(ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT,
                            "Message retry does not match the committed identity");
                }
            }
            log.debug("Idempotent replay detected for key: {}", key);
            return CommandExecutionResult.success(rec.assignedSeq(), rec.resultPayload(), null);
        } else if (check.status() == IdempotencyTracker.Status.CONFLICT) {
            log.warn("Idempotency conflict detected for key: {}", key);
            return CommandExecutionResult.failure(
                    ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT,
                    "ClientMessageId already used with different content"
            );
        }

        // 2. Dispatch command to deterministic mutation handler
        CommandExecutionResult result = dispatch(command);

        // 3. Cache successful results in idempotency tracker
        if (result.isSuccess() && key.isIdempotencyEnabled()) {
            IdempotencyRecord record = new IdempotencyRecord(
                    key,
                    result.assignedSeq(),
                    result.event() != null ? result.event().eventId() : UUID.randomUUID(),
                    command.contentHash(),
                    result.payload(),
                    System.currentTimeMillis(),
                    semanticFingerprint
            );
            idempotencyTracker.record(record);
        }

        return result;
    }

    /**
     * Versioned digest of every canonical domain command body. The random
     * command UUID and timestamp
     * are not part of a business retry. SEND_MESSAGE may regenerate a
     * proposed message UUID; the committed UUID remains receipt authority.
     */
    private static String semanticFingerprint(DomainCommand command) {
        DomainCommand normalized = command;
        if (command instanceof SendMessageCommand send) {
            UUID unused = new UUID(0L, 0L);
            normalized = new SendMessageCommand(unused, 0L, send.callerUserId(),
                    send.callerDeviceId(), send.clientMessageId(), unused,
                    send.conversationId(), send.content(), send.attachment(), send.replyToMessageId());
        }
        ByteBuffer bytes = normalized.encode().duplicate();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // Preserve the two-byte operation discriminator, skip the
            // command UUID and timestamp, then include every payload byte.
            digest.update(bytes.get(0));
            digest.update(bytes.get(1));
            bytes.position(2 + 16 + 8);
            digest.update(bytes);
            return "v1:" + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private CommandExecutionResult dispatch(DomainCommand command) {
        // Receipt records are internal commands, not public COMMAND frame types.
        if (command instanceof AcknowledgeReceiptCommand receipt) {
            return handleAcknowledgeReceipt(receipt);
        }
        return switch (command.type()) {
            case REGISTER_USER -> handleRegisterUser((RegisterUserCommand) command);
            case UPDATE_PROFILE -> handleUpdateProfile((UpdateProfileCommand) command);
            case FRIEND_USER -> handleFriendUser((FriendUserCommand) command);
            case UNFRIEND_USER -> handleUnfriendUser((UnfriendUserCommand) command);
            case BLOCK_USER -> handleBlockUser((BlockUserCommand) command);
            case UNBLOCK_USER -> handleUnblockUser((UnblockUserCommand) command);
            case CREATE_CONVERSATION -> handleCreateConversation((CreateConversationCommand) command);
            case ADD_MEMBER -> handleAddMember((AddMemberCommand) command);
            case REMOVE_MEMBER -> handleRemoveMember((RemoveMemberCommand) command);
            case SEND_MESSAGE -> handleSendMessage((SendMessageCommand) command);
            case EDIT_MESSAGE -> handleEditMessage((EditMessageCommand) command);
            case DELETE_MESSAGE -> handleDeleteMessage((DeleteMessageCommand) command);
            case ADD_REACTION -> handleAddReaction((AddReactionCommand) command);
            case REMOVE_REACTION -> handleRemoveReaction((RemoveReactionCommand) command);
            default -> CommandExecutionResult.failure(ErrorCode.DOMAIN_INVALID_INPUT, "Unknown command");
        };
    }

    private CommandExecutionResult handleRegisterUser(RegisterUserCommand cmd) {
        if (usersByUsername.containsKey(cmd.username().toLowerCase())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_USER_ALREADY_EXISTS, "Username already taken");
        }

        User user = new User(
                cmd.callerUserId(),
                cmd.username(),
                cmd.passwordHash(),
                cmd.displayName(),
                cmd.bio(),
                cmd.avatarUrl(),
                cmd.timestamp(),
                UserStatus.OFFLINE,
                cmd.timestamp()
        );

        usersByUsername.put(user.username().toLowerCase(), user);
        usersById.put(user.userId(), user);

        byte[] payload = user.userId().getBytes(StandardCharsets.UTF_8);
        return CommandExecutionResult.success(-1L, payload);
    }

    private CommandExecutionResult handleUpdateProfile(UpdateProfileCommand cmd) {
        User user = usersById.get(cmd.callerUserId());
        if (user == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_USER_NOT_FOUND, "User not found");
        }

        if (!cmd.displayName().isEmpty()) {
            user.setDisplayName(cmd.displayName());
        }
        if (!cmd.bio().isEmpty()) {
            user.setBio(cmd.bio());
        }
        if (!cmd.avatarUrl().isEmpty()) {
            user.setAvatarUrl(cmd.avatarUrl());
        }

        return CommandExecutionResult.success(-1L, "OK".getBytes(StandardCharsets.UTF_8));
    }

    private CommandExecutionResult handleFriendUser(FriendUserCommand cmd) {
        User caller = usersById.get(cmd.callerUserId());
        User target = usersById.get(cmd.targetUserId());
        if (caller == null || target == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_USER_NOT_FOUND, "One or both users not found");
        }

        if (socialGraph.isBlockedEitherWay(cmd.callerUserId(), cmd.targetUserId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_USER_BLOCKED, "Cannot friend a blocked user");
        }

        socialGraph.addFriend(cmd.callerUserId(), cmd.targetUserId());
        return CommandExecutionResult.success(-1L, "OK".getBytes(StandardCharsets.UTF_8));
    }

    private CommandExecutionResult handleUnfriendUser(UnfriendUserCommand cmd) {
        socialGraph.removeFriend(cmd.callerUserId(), cmd.targetUserId());
        return CommandExecutionResult.success(-1L, "OK".getBytes(StandardCharsets.UTF_8));
    }

    private CommandExecutionResult handleBlockUser(BlockUserCommand cmd) {
        User target = usersById.get(cmd.targetUserId());
        if (target == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_USER_NOT_FOUND, "Target user not found");
        }

        socialGraph.blockUser(cmd.callerUserId(), cmd.targetUserId());
        return CommandExecutionResult.success(-1L, "OK".getBytes(StandardCharsets.UTF_8));
    }

    private CommandExecutionResult handleUnblockUser(UnblockUserCommand cmd) {
        socialGraph.unblockUser(cmd.callerUserId(), cmd.targetUserId());
        return CommandExecutionResult.success(-1L, "OK".getBytes(StandardCharsets.UTF_8));
    }

    private CommandExecutionResult handleCreateConversation(CreateConversationCommand cmd) {
        if (cmd.convType() == ConversationType.DIRECT) {
            if (cmd.memberUserIds().size() != 2) {
                return CommandExecutionResult.failure(ErrorCode.DOMAIN_INVALID_INPUT, "Direct chat requires exactly 2 members");
            }
            String u1 = cmd.memberUserIds().get(0);
            String u2 = cmd.memberUserIds().get(1);

            if (socialGraph.isBlockedEitherWay(u1, u2)) {
                return CommandExecutionResult.failure(ErrorCode.DOMAIN_USER_BLOCKED, "Cannot start chat with blocked user");
            }

            // Check if direct conversation already exists between these users
            for (Conversation existing : conversations.values()) {
                if (existing.type() == ConversationType.DIRECT
                        && existing.isMember(u1) && existing.isMember(u2)) {
                    byte[] payload = existing.conversationId().toString().getBytes(StandardCharsets.UTF_8);
                    return CommandExecutionResult.success(-1L, payload);
                }
            }
        }

        Conversation conv = new Conversation(
                cmd.conversationId(),
                cmd.convType(),
                cmd.title(),
                cmd.timestamp(),
                cmd.callerUserId(),
                0L
        );

        if (cmd.convType() == ConversationType.DIRECT) {
            for (String memberId : cmd.memberUserIds()) {
                conv.addMember(ConversationMember.of(memberId, MemberRole.MEMBER));
            }
        } else {
            conv.addMember(ConversationMember.of(cmd.callerUserId(), MemberRole.OWNER));
            for (String memberId : cmd.memberUserIds()) {
                if (!memberId.equals(cmd.callerUserId())) {
                    conv.addMember(ConversationMember.of(memberId, MemberRole.MEMBER));
                }
            }
        }

        conversations.put(conv.conversationId(), conv);
        byte[] payload = conv.conversationId().toString().getBytes(StandardCharsets.UTF_8);
        return CommandExecutionResult.success(-1L, payload);
    }

    private CommandExecutionResult handleAddMember(AddMemberCommand cmd) {
        Conversation conv = conversations.get(cmd.conversationId());
        if (conv == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_CONVERSATION_NOT_FOUND, "Conversation not found");
        }

        if (conv.type() == ConversationType.DIRECT) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_INVALID_INPUT, "Cannot add members to direct chat");
        }

        ConversationMember caller = conv.getMember(cmd.callerUserId());
        if (caller == null || caller.role() == MemberRole.MEMBER) {
            return CommandExecutionResult.failure(ErrorCode.AUTH_FORBIDDEN, "Only OWNER or ADMIN may add members");
        }

        if (socialGraph.isBlockedEitherWay(cmd.callerUserId(), cmd.targetUserId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_USER_BLOCKED, "Cannot add blocked user");
        }

        ConversationMember existing = conv.getMember(cmd.targetUserId());
        if (cmd.strictRoleHierarchy() &&
                (!caller.role().canManage(cmd.role()) ||
                        (existing != null && !caller.role().canManage(existing.role())))) {
            // Both the current and requested role must be strictly below
            // the caller. Ownership transfer has no dedicated command.
            return CommandExecutionResult.failure(ErrorCode.AUTH_FORBIDDEN,
                    "Insufficient privileges to grant or change member role");
        }
        long newSeq = conv.nextSeq();
        if (existing == null) {
            conv.addMember(new ConversationMember(cmd.targetUserId(), cmd.role(),
                    cmd.timestamp(), 0L, 0L, newSeq));
        } else {
            // Updating an active member's role does not establish a new join.
            existing.setRole(cmd.role());
        }

        MemberJoinedEvent event = new MemberJoinedEvent(
                UUID.randomUUID(), conv.conversationId(), newSeq, cmd.callerUserId(),
                cmd.timestamp(), cmd.targetUserId(), cmd.role()
        );

        return CommandExecutionResult.success(newSeq, "OK".getBytes(StandardCharsets.UTF_8), event);
    }

    private CommandExecutionResult handleRemoveMember(RemoveMemberCommand cmd) {
        Conversation conv = conversations.get(cmd.conversationId());
        if (conv == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_CONVERSATION_NOT_FOUND, "Conversation not found");
        }

        ConversationMember caller = conv.getMember(cmd.callerUserId());
        if (caller == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_NOT_A_MEMBER, "Caller is not a member");
        }

        boolean isSelf = cmd.callerUserId().equals(cmd.targetUserId());
        if (!isSelf) {
            // An ordinary member is not permitted to remove anyone else,
            // regardless of whether the requested target exists.
            if (caller.role() == MemberRole.MEMBER) {
                return CommandExecutionResult.failure(ErrorCode.AUTH_FORBIDDEN, "Insufficient privileges to remove member");
            }
            ConversationMember target = conv.getMember(cmd.targetUserId());
            if (target == null) {
                return CommandExecutionResult.failure(ErrorCode.DOMAIN_NOT_A_MEMBER, "Target is not a member");
            }
            if (!caller.role().canManage(target.role())) {
                return CommandExecutionResult.failure(ErrorCode.AUTH_FORBIDDEN, "Insufficient privileges to remove member");
            }
        }

        conv.removeMember(cmd.targetUserId());
        long newSeq = conv.nextSeq();
        return CommandExecutionResult.success(newSeq, "OK".getBytes(StandardCharsets.UTF_8));
    }

    private CommandExecutionResult handleSendMessage(SendMessageCommand cmd) {
        Conversation conv = conversations.get(cmd.conversationId());
        if (conv == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_CONVERSATION_NOT_FOUND, "Conversation not found");
        }

        if (!conv.isMember(cmd.callerUserId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_NOT_A_MEMBER, "Caller is not a member of conversation");
        }

        if (conv.type() == ConversationType.DIRECT) {
            for (String memberId : conv.members().keySet()) {
                if (!memberId.equals(cmd.callerUserId()) && socialGraph.isBlockedEitherWay(cmd.callerUserId(), memberId)) {
                    return CommandExecutionResult.failure(ErrorCode.DOMAIN_USER_BLOCKED, "Communication blocked");
                }
            }
        }

        // References are scoped to this conversation. A missing and a
        // foreign parent return the same error, without leaking its location.
        if (cmd.replyToMessageId() != null) {
            Message parent = messagesById.get(cmd.replyToMessageId());
            if (parent == null || !parent.conversationId().equals(cmd.conversationId()) || parent.isDeleted()) {
                return CommandExecutionResult.failure(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND, "Reply target not found");
            }
        }
        // Fresh commands cannot overwrite the authoritative UUID index.
        // Exact retries were handled above without allocating a new sequence.
        if (messagesById.containsKey(cmd.messageId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_INVALID_INPUT, "Message ID already exists");
        }

        // Establish original content identity before allocating a sequence.
        // This must never be recomputed from an edited or deleted projection.
        final String originalSendDigest;
        try {
            originalSendDigest = OriginalSendIdentity.digest(cmd);
        } catch (IllegalArgumentException invalid) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_INVALID_INPUT,
                    "Message cannot be encoded for original send identity");
        }

        // Strictly monotonic sequence assignment within this conversation lane
        long assignedSeq = conv.nextSeq();

        Message message = new Message(
                cmd.messageId(),
                cmd.conversationId(),
                assignedSeq,
                cmd.callerUserId(),
                cmd.clientMessageId(),
                cmd.content(),
                cmd.timestamp(),
                0L,
                false,
                cmd.attachment(),
                cmd.replyToMessageId(), 0L, null, originalSendDigest
        );

        conversationMessages.computeIfAbsent(conv.conversationId(), k -> new ConcurrentSkipListMap<>())
                .put(assignedSeq, message);
        messagesById.put(message.messageId(), message);
        searchIndex.indexMessage(message);

        MessageSentEvent event = new MessageSentEvent(
                UUID.randomUUID(), conv.conversationId(), assignedSeq, cmd.callerUserId(),
                cmd.timestamp(), message.messageId(), cmd.clientMessageId(), cmd.content(), cmd.attachment(),
                cmd.replyToMessageId()
        );

        byte[] payload = message.messageId().toString().getBytes(StandardCharsets.UTF_8);
        return CommandExecutionResult.success(assignedSeq, payload, event);
    }

    private CommandExecutionResult handleEditMessage(EditMessageCommand cmd) {
        Conversation conv = conversations.get(cmd.conversationId());
        if (conv == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_CONVERSATION_NOT_FOUND, "Conversation not found");
        }

        if (!conv.isMember(cmd.callerUserId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_NOT_A_MEMBER, "Not a conversation member");
        }

        Message message = messagesById.get(cmd.messageId());
        if (message == null || !message.conversationId().equals(cmd.conversationId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND, "Message not found");
        }

        if (!message.senderUserId().equals(cmd.callerUserId())) {
            return CommandExecutionResult.failure(ErrorCode.AUTH_FORBIDDEN, "Only message author may edit");
        }

        if (message.isDeleted()) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_INVALID_INPUT, "Message has been deleted");
        }

        long assignedSeq = conv.nextSeq();
        message.edit(cmd.newContent(), cmd.timestamp(), assignedSeq, cmd.callerUserId());
        searchIndex.updateMessage(message.messageId(), cmd.newContent(), cmd.timestamp());

        MessageEditedEvent event = new MessageEditedEvent(
                UUID.randomUUID(), conv.conversationId(), assignedSeq, cmd.callerUserId(),
                cmd.timestamp(), message.messageId(), cmd.newContent()
        );

        return CommandExecutionResult.success(assignedSeq, "OK".getBytes(StandardCharsets.UTF_8), event);
    }

    private CommandExecutionResult handleDeleteMessage(DeleteMessageCommand cmd) {
        Conversation conv = conversations.get(cmd.conversationId());
        if (conv == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_CONVERSATION_NOT_FOUND, "Conversation not found");
        }

        if (!conv.isMember(cmd.callerUserId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_NOT_A_MEMBER, "Not a conversation member");
        }

        Message message = messagesById.get(cmd.messageId());
        if (message == null || !message.conversationId().equals(cmd.conversationId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND, "Message not found");
        }

        ConversationMember caller = conv.getMember(cmd.callerUserId());
        boolean isAuthor = message.senderUserId().equals(cmd.callerUserId());
        boolean isOwner = caller != null && caller.role() == MemberRole.OWNER;

        if (!isAuthor && !isOwner) {
            return CommandExecutionResult.failure(ErrorCode.AUTH_FORBIDDEN, "Insufficient permissions to delete message");
        }

        if (message.isDeleted()) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_INVALID_INPUT, "Message has been deleted");
        }

        long assignedSeq = conv.nextSeq();
        message.delete(cmd.timestamp(), assignedSeq, cmd.callerUserId());
        searchIndex.removeMessage(message.messageId());

        MessageDeletedEvent event = new MessageDeletedEvent(
                UUID.randomUUID(), conv.conversationId(), assignedSeq, cmd.callerUserId(),
                cmd.timestamp(), message.messageId()
        );

        return CommandExecutionResult.success(assignedSeq, "OK".getBytes(StandardCharsets.UTF_8), event);
    }

    private CommandExecutionResult handleAddReaction(AddReactionCommand cmd) {
        Conversation conv = conversations.get(cmd.conversationId());
        if (conv == null || !conv.isMember(cmd.callerUserId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_NOT_A_MEMBER, "Not a conversation member");
        }

        Message message = messagesById.get(cmd.messageId());
        if (message == null || !message.conversationId().equals(cmd.conversationId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND, "Message not found");
        }

        if (message.isDeleted()) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_INVALID_INPUT, "Message has been deleted");
        }

        long assignedSeq = conv.nextSeq();
        message.addReaction(cmd.emoji(), cmd.callerUserId());

        ReactionAddedEvent event = new ReactionAddedEvent(
                UUID.randomUUID(), conv.conversationId(), assignedSeq, cmd.callerUserId(),
                cmd.timestamp(), message.messageId(), cmd.emoji()
        );

        return CommandExecutionResult.success(assignedSeq, "OK".getBytes(StandardCharsets.UTF_8), event);
    }

    private CommandExecutionResult handleRemoveReaction(RemoveReactionCommand cmd) {
        Conversation conv = conversations.get(cmd.conversationId());
        if (conv == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_CONVERSATION_NOT_FOUND, "Conversation not found");
        }
        if (!conv.isMember(cmd.callerUserId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_NOT_A_MEMBER, "Not a conversation member");
        }

        Message message = messagesById.get(cmd.messageId());
        if (message == null || !message.conversationId().equals(cmd.conversationId())) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_MESSAGE_NOT_FOUND, "Message not found");
        }

        if (message.isDeleted()) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_INVALID_INPUT, "Message has been deleted");
        }

        long assignedSeq = conv.nextSeq();
        message.removeReaction(cmd.emoji(), cmd.callerUserId());

        // The removal owns a sequence like the addition and must be
        // delivered to every member on the same conversation lane.
        UUID eventId = UUID.nameUUIDFromBytes(("reaction-removed:" + conv.conversationId() + ":" + assignedSeq)
                .getBytes(StandardCharsets.UTF_8));
        ReactionRemovedEvent event = new ReactionRemovedEvent(
                eventId, conv.conversationId(), assignedSeq, cmd.callerUserId(),
                cmd.timestamp(), message.messageId(), cmd.emoji()
        );
        return CommandExecutionResult.success(assignedSeq, "OK".getBytes(StandardCharsets.UTF_8), event);
    }

    private CommandExecutionResult handleAcknowledgeReceipt(AcknowledgeReceiptCommand cmd) {
        Conversation conv = conversations.get(cmd.conversationId());
        if (conv == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_CONVERSATION_NOT_FOUND, "Conversation not found");
        }

        ConversationMember member = conv.getMember(cmd.callerUserId());
        if (member == null) {
            return CommandExecutionResult.failure(ErrorCode.DOMAIN_NOT_A_MEMBER, "Caller is not a member");
        }

        if (cmd.ackType() == 1) { // DELIVERED
            member.setLastDeliveredSeq(cmd.upToSeq());
        } else if (cmd.ackType() == 2) { // READ
            member.setLastReadSeq(cmd.upToSeq());
        }

        long assignedSeq = conv.nextSeq();
        ReceiptAcknowledgedEvent event = new ReceiptAcknowledgedEvent(
                UUID.randomUUID(), conv.conversationId(), assignedSeq, cmd.callerUserId(),
                cmd.timestamp(), cmd.ackType(), cmd.upToSeq()
        );

        return CommandExecutionResult.success(assignedSeq, "OK".getBytes(StandardCharsets.UTF_8), event);
    }

    // Read queries

    public User getUserById(String userId) {
        return usersById.get(userId);
    }

    public User getUserByUsername(String username) {
        if (username == null) {
            return null;
        }
        return usersByUsername.get(username.toLowerCase());
    }

    public Conversation getConversation(UUID convId) {
        return conversations.get(convId);
    }

    public List<Conversation> listConversationsForUser(String userId) {
        List<Conversation> result = new ArrayList<>();
        for (Conversation c : conversations.values()) {
            if (c.isMember(userId)) {
                result.add(c);
            }
        }
        return result;
    }

    /** Internal ascending message retrieval, inclusive of fromSeq. */
    public synchronized List<Message> getMessages(UUID convId, long fromSeq, int limit) {
        return messagePage(convId, fromSeq, limit, null, null);
    }

    /** Apply current membership, history epoch and block policy before the page limit. */
    public synchronized List<Message> visibleMessages(
            UUID convId, String userId, long fromSeq, int limit) {
        Conversation conversation = conversations.get(convId);
        if (conversation == null || userId == null || !conversation.isMember(userId)) {
            return List.of();
        }
        if (conversation.historyVisibility() == HistoryVisibility.FROM_JOIN) {
            ConversationMember member = conversation.getMember(userId);
            if (member == null || member.joinedSeq() < 0) return List.of();
            long joinedSeq = member.joinedSeq();
            fromSeq = Math.max(fromSeq, joinedSeq);
        }
        return messagePage(convId, fromSeq, limit, conversation, userId);
    }

    /** Immutable, authorized replay projection captured at one domain boundary. */
    public record ReplayProjection(MessageSentEvent send, ContentSnapshot mutation,
                                   String originalSendDigest) {
        public ReplayProjection(MessageSentEvent send, ContentSnapshot mutation) {
            this(send, mutation, null);
        }
    }

    public synchronized List<ReplayProjection> visibleReplayMessages(
            UUID conversationId, String userId, long fromSeq, int limit, boolean includeMutation) {
        var rows = new ArrayList<ReplayProjection>();
        for (Message message : visibleMessages(conversationId, userId, fromSeq, limit)) {
            rows.add(captureReplayProjection(message, userId, includeMutation));
        }
        return rows;
    }

    private ReplayProjection captureReplayProjection(Message message, String userId, boolean includeMutation) {
        var mutation = includeMutation
                ? contentSnapshot(message.conversationId(), userId, message.messageId()).orElse(null)
                : null;
        var send = new MessageSentEvent(UUID.randomUUID(), message.conversationId(), message.seq(),
                message.senderUserId(), message.sentAt(), message.messageId(),
                message.clientMessageId(), message.content(), message.attachment(),
                message.replyToMessageId());
        return new ReplayProjection(send, mutation, message.originalSendDigest());
    }

    public record ReplayPage(UUID conversationId, long afterSeq, long watermark,
                             long nextAfterSeq, List<ReplayProjection> messages, boolean hasMore) {
        public ReplayPage { messages = List.copyOf(messages); }
    }

    /**
     * A stable upper send-sequence fence for bounded catch-up. Authorization
     * is evaluated for each page; the watermark is a sequence fence, not a
     * frozen content version. A sparse index seeks directly to actual sends.
     */
    public synchronized Optional<ReplayPage> visibleReplayPage(UUID conversationId, String userId,
            long afterSeq, long requestedWatermark, int limit, boolean includeMutation) {
        if (afterSeq < 0 || requestedWatermark < 0 || limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Invalid replay page interval");
        }
        Conversation conversation = conversations.get(conversationId);
        if (conversation == null || userId == null || !conversation.isMember(userId)) {
            return Optional.empty();
        }
        long watermark = requestedWatermark == 0 ? conversation.currentSeq() : requestedWatermark;
        if (afterSeq > watermark || watermark > conversation.currentSeq()) {
            throw new IllegalArgumentException("Replay watermark outside committed history");
        }
        List<ReplayProjection> projections = new ArrayList<>(limit);
        long next = afterSeq;
        boolean more = false;
        NavigableMap<Long, Message> rows = conversationMessages.get(conversationId);
        if (rows != null) {
            for (Message message : rows.tailMap(afterSeq, false).values()) {
                if (message.seq() > watermark) break;
                if (!isVisibleParent(conversation, userId, message)) continue;
                if (projections.size() == limit) {
                    more = true; // actual next visible send exists inside the fence
                    break;
                }
                projections.add(captureReplayProjection(message, userId, includeMutation));
                next = message.seq();
            }
        }
        return Optional.of(new ReplayPage(conversationId, afterSeq, watermark, next, projections, more));
    }

    private List<Message> messagePage(UUID convId, long fromSeq, int limit,
                                      Conversation conversation, String userId) {
        NavigableMap<Long, Message> msgs = conversationMessages.get(convId);
        if (msgs == null || limit <= 0) return List.of();
        List<Message> result = new ArrayList<>();
        // Sequence numbers are sparse: mutations and membership commands
        // also consume positions. Seek actual sends rather than walking gaps.
        for (Message message : msgs.tailMap(fromSeq, true).values()) {
            if (conversation == null || isVisibleParent(conversation, userId, message)) {
                result.add(message);
                if (result.size() == limit) break;
            }
        }
        return result;
    }

    private boolean isVisibleParent(Conversation conversation, String userId, Message message) {
        return message != null && conversation.conversationId().equals(message.conversationId())
                && conversation.canAccessHistory(userId, message.seq())
                && !socialGraph.isBlockedEitherWay(userId, message.senderUserId());
    }

    /**
     * Resolve recipients for queued message-bearing events at fanout time.
     * Mutation sequence numbers do not move an older parent across a join,
     * and a later block applies to the parent's original sender.
     */
    public synchronized List<String> deliveryRecipients(DomainEvent event) {
        Conversation conversation = conversations.get(event.conversationId());
        if (conversation == null) return List.of();
        UUID parentId = null;
        if (event instanceof MessageSentEvent sent) parentId = sent.messageId();
        else if (event instanceof MessageEditedEvent edited) parentId = edited.messageId();
        else if (event instanceof MessageDeletedEvent deleted) parentId = deleted.messageId();
        else if (event instanceof ReactionAddedEvent added) parentId = added.messageId();
        else if (event instanceof ReactionRemovedEvent removed) parentId = removed.messageId();

        Message parent = parentId == null ? null : messagesById.get(parentId);
        var recipients = new ArrayList<String>();
        for (ConversationMember member : conversation.members().values()) {
            if (parentId == null || isVisibleParent(conversation, member.userId(), parent)) {
                recipients.add(member.userId());
            }
        }
        return List.copyOf(recipients);
    }

    public record ContentSnapshot(UUID conversationId, UUID messageId, long sendSeq,
                                  long mutationSeq, long watermark, String senderUserId,
                                  String mutationActorUserId, UUID replyToMessageId,
                                  long editedAt, boolean deleted, String content) {}

    /**
     * Capture one known parent under the same monitor as the committed edit/delete.
     * A missing, hidden, unversioned or oversize parent yields no authoritative result.
     */
    public synchronized Optional<ContentSnapshot> contentSnapshot(
            UUID convId, String userId, UUID parent) {
        Conversation conversation = conversations.get(convId);
        if (conversation == null || userId == null || !conversation.isMember(userId)) {
            return Optional.empty();
        }
        Message message = messagesById.get(parent);
        if (!isVisibleParent(conversation, userId, message)) {
            return Optional.empty();
        }
        long watermark = conversation.currentSeq();
        long version = message.mutationSeq();
        String actor = message.mutationActorUserId();
        if (version <= message.seq() || version > watermark || actor == null || actor.isBlank()) {
            return Optional.empty();
        }
        String content = message.isDeleted() ? "" : message.content();
        int senderBytes = message.senderUserId().getBytes(StandardCharsets.UTF_8).length;
        int actorBytes = actor.getBytes(StandardCharsets.UTF_8).length;
        int contentBytes = content.getBytes(StandardCharsets.UTF_8).length;
        // The response uses three short UTF-8 strings and fixed identity fields;
        // refuse rather than truncate a snapshot that cannot fit one bounded frame.
        long bytes = 72L + (message.replyToMessageId() == null ? 0 : 16) +
                senderBytes + actorBytes + contentBytes;
        if (senderBytes > 65535 || actorBytes > 65535 || contentBytes > 65535 ||
                bytes > 65536) return Optional.empty();
        return Optional.of(new ContentSnapshot(convId, parent, message.seq(), version, watermark,
                message.senderUserId(), actor, message.replyToMessageId(), message.editedAt(),
                message.isDeleted(), content));
    }

    public record ReactionActor(String emoji, String userId) {}
    public record ReactionSnapshot(UUID messageId, long watermark,
                                   boolean complete, List<ReactionActor> actors) {}

    /**
     * Capture the reaction state and its conversation high-water mark under
     * the same monitor as committed mutations. An oversize state is never
     * represented as a truncated authoritative set.
     */
    public synchronized List<ReactionSnapshot> reactionSnapshots(
            UUID convId, String userId, Collection<UUID> parents) {
        Conversation conversation = conversations.get(convId);
        if (conversation == null || !conversation.isMember(userId)) return List.of();
        if (parents.size() > 200) throw new IllegalArgumentException("Too many reaction parents");
        long watermark = conversation.currentSeq();
        var snapshots = new ArrayList<ReactionSnapshot>();
        for (UUID parent : new LinkedHashSet<>(parents)) {
            Message m = messagesById.get(parent);
            if (!isVisibleParent(conversation, userId, m) || m.isDeleted()) continue;
            var actors = new ArrayList<ReactionActor>();
            int bytes = 19;
            boolean complete = true;
            outer: for (var reaction : m.reactions().entrySet()) {
                for (String actor : reaction.getValue()) {
                    int e = reaction.getKey().getBytes(StandardCharsets.UTF_8).length;
                    int u = actor.getBytes(StandardCharsets.UTF_8).length;
                    if (actors.size() == 256 || e > 65535 || u > 65535 ||
                            bytes + 4 + e + u > 65536) {
                        complete = false;
                        break outer;
                    }
                    bytes += 4 + e + u;
                    actors.add(new ReactionActor(reaction.getKey(), actor));
                }
            }
            if (complete) actors.sort(Comparator.comparing(ReactionActor::emoji)
                    .thenComparing(ReactionActor::userId));
            snapshots.add(new ReactionSnapshot(parent, watermark, complete,
                    complete ? List.copyOf(actors) : List.of()));
        }
        return List.copyOf(snapshots);
    }

    public SocialGraph socialGraph() {
        return socialGraph;
    }

    public IdempotencyTracker idempotencyTracker() {
        return idempotencyTracker;
    }

    public synchronized SnapshotCodec.DomainSnapshot createSnapshot() {
        List<User.UserSnapshot> userSnapshots = new ArrayList<>();
        allUsers().values().forEach(u -> userSnapshots.add(u.toSnapshot()));

        List<Conversation.ConversationSnapshot> convSnapshots = new ArrayList<>();
        allConversations().values().forEach(c -> convSnapshots.add(c.toSnapshot()));

        List<Message.MessageSnapshot> messageSnapshots = new ArrayList<>();
        for (Conversation c : allConversations().values()) {
            // A snapshot is a complete durable state image, not a paginated
            // history response. Traverse the actual sparse send index under
            // the same state-machine lock as apply/restore.
            NavigableMap<Long, Message> sent = conversationMessages.get(c.conversationId());
            if (sent != null) {
                sent.tailMap(1L, true).values().forEach(m -> messageSnapshots.add(m.toSnapshot()));
            }
        }

        return new SnapshotCodec.DomainSnapshot(
                lastAppliedIndex(),
                userSnapshots,
                convSnapshots,
                messageSnapshots,
                socialGraph().toSnapshot(),
                new ArrayList<>(idempotencyTracker().allRecords().values())
        );
    }

    public synchronized void restoreFromSnapshot(SnapshotCodec.DomainSnapshot snapshot) {
        restore(snapshot);
    }

    public synchronized void restore(SnapshotCodec.DomainSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }

        usersByUsername.clear();
        usersById.clear();
        conversations.clear();
        conversationMessages.clear();
        messagesById.clear();

        if (snapshot.users() != null) {
            for (User.UserSnapshot u : snapshot.users()) {
                User user = new User(
                        u.userId(), u.username(), u.passwordHash(), u.displayName(),
                        u.bio(), u.avatarUrl(), u.createdAt(), u.status(), u.lastSeenAt()
                );
                usersByUsername.put(user.username().toLowerCase(), user);
                usersById.put(user.userId(), user);
            }
        }

        if (snapshot.conversations() != null) {
            for (Conversation.ConversationSnapshot c : snapshot.conversations()) {
                Conversation conv = new Conversation(
                        c.conversationId(), c.type(), c.name(), c.createdAt(), c.creatorUserId(), c.currentSeq()
                );
                if (c.historyVisibility() != null) {
                    conv.setHistoryVisibility(c.historyVisibility());
                }
                if (c.members() != null) {
                    for (Conversation.MemberSnapshot m : c.members()) {
                        conv.addMember(new ConversationMember(
                                m.userId(), m.role(), m.joinedAt(), m.lastDeliveredSeq(), m.lastReadSeq(),
                                m.joinedSeq() == null ? ConversationMember.UNKNOWN_JOIN_SEQ : m.joinedSeq()
                        ));
                    }
                }
                conversations.put(conv.conversationId(), conv);
            }
        }

        if (snapshot.messages() != null) {
            for (Message.MessageSnapshot m : snapshot.messages()) {
                Message msg = new Message(
                        m.messageId(), m.conversationId(), m.seq(), m.senderUserId(),
                        m.clientMessageId(), m.content(), m.sentAt(), m.editedAt(), m.deleted(), m.attachment(),
                        m.replyToMessageId(), m.mutationSeq(), m.mutationActorUserId(), m.originalSendDigest()
                );
                if (m.reactions() != null) {
                    m.reactions().forEach((emoji, userList) -> {
                        for (String uid : userList) {
                            msg.addReaction(emoji, uid);
                        }
                    });
                }
                conversationMessages.computeIfAbsent(msg.conversationId(), k -> new ConcurrentSkipListMap<>())
                        .put(msg.seq(), msg);
                messagesById.put(msg.messageId(), msg);
            }
        }

        if (snapshot.socialGraph() != null) {
            socialGraph.restore(snapshot.socialGraph());
        }

        if (snapshot.idempotencyRecords() != null) {
            idempotencyTracker.restore(snapshot.idempotencyRecords());
        }

        setLastAppliedIndex(snapshot.lastAppliedIndex());
        searchIndex.rebuild(this);
        log.info("Restored DomainStateMachine from snapshot at index {}", snapshot.lastAppliedIndex());
    }

    public Map<String, User> allUsers() {
        return Collections.unmodifiableMap(usersById);
    }

    public Map<UUID, Conversation> allConversations() {
        return Collections.unmodifiableMap(conversations);
    }
}
