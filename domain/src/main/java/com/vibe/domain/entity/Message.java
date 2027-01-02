package com.vibe.domain.entity;

import com.vibe.domain.command.OriginalSendIdentity;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Domain entity representing a persistent, ordered message within a conversation.
 */
public final class Message {

    private final UUID messageId;
    private final UUID conversationId;
    private final long seq;
    private final String senderUserId;
    private final String clientMessageId;
    private String content;
    private final long sentAt;
    private long editedAt;
    private boolean deleted;
    // Zero/null means no recorded committed content mutation (including legacy snapshots).
    private long mutationSeq;
    private String mutationActorUserId;
    private final Map<String, Set<String>> reactions = new ConcurrentHashMap<>();
    private AttachmentInfo attachment;
    private final UUID replyToMessageId;
    // Null is genuinely unknown: never infer original content from a legacy snapshot.
    private final String originalSendDigest;

    public Message(
            UUID messageId,
            UUID conversationId,
            long seq,
            String senderUserId,
            String clientMessageId,
            String content,
            long sentAt,
            long editedAt,
            boolean deleted,
            AttachmentInfo attachment
    ) {
        this(messageId, conversationId, seq, senderUserId, clientMessageId, content, sentAt, editedAt, deleted, attachment, null);
    }

    public Message(
            UUID messageId,
            UUID conversationId,
            long seq,
            String senderUserId,
            String clientMessageId,
            String content,
            long sentAt,
            long editedAt,
            boolean deleted,
            AttachmentInfo attachment,
            UUID replyToMessageId
    ) {
        this(messageId, conversationId, seq, senderUserId, clientMessageId, content, sentAt,
                editedAt, deleted, attachment, replyToMessageId, 0L, null);
    }

    public Message(
            UUID messageId,
            UUID conversationId,
            long seq,
            String senderUserId,
            String clientMessageId,
            String content,
            long sentAt,
            long editedAt,
            boolean deleted,
            AttachmentInfo attachment,
            UUID replyToMessageId,
            long mutationSeq,
            String mutationActorUserId
    ) {
        this(messageId, conversationId, seq, senderUserId, clientMessageId, content, sentAt,
                editedAt, deleted, attachment, replyToMessageId, mutationSeq, mutationActorUserId, null);
    }

    public Message(UUID messageId, UUID conversationId, long seq, String senderUserId,
                   String clientMessageId, String content, long sentAt, long editedAt,
                   boolean deleted, AttachmentInfo attachment, UUID replyToMessageId,
                   long mutationSeq, String mutationActorUserId, String originalSendDigest) {
        this.messageId = Objects.requireNonNull(messageId, "messageId must not be null");
        this.conversationId = Objects.requireNonNull(conversationId, "conversationId must not be null");
        this.seq = seq;
        this.senderUserId = Objects.requireNonNull(senderUserId, "senderUserId must not be null");
        this.clientMessageId = clientMessageId != null ? clientMessageId : "";
        this.content = content != null ? content : "";
        this.sentAt = sentAt > 0 ? sentAt : System.currentTimeMillis();
        this.editedAt = editedAt;
        this.deleted = deleted;
        this.attachment = attachment;
        this.replyToMessageId = replyToMessageId;
        this.originalSendDigest = OriginalSendIdentity.isCanonical(originalSendDigest) ? originalSendDigest : null;
        if (mutationSeq > seq && mutationActorUserId != null && !mutationActorUserId.isBlank()) {
            this.mutationSeq = mutationSeq;
            this.mutationActorUserId = mutationActorUserId;
        }
    }

    public String originalSendDigest() {
        return originalSendDigest;
    }

    public UUID replyToMessageId() {
        return replyToMessageId;
    }

    public UUID messageId() {
        return messageId;
    }

    public UUID conversationId() {
        return conversationId;
    }

    public long seq() {
        return seq;
    }

    public String senderUserId() {
        return senderUserId;
    }

    public String clientMessageId() {
        return clientMessageId;
    }

    public String content() {
        return content;
    }

    public long sentAt() {
        return sentAt;
    }

    public long editedAt() {
        return editedAt;
    }

    public boolean isDeleted() {
        return deleted;
    }

    public AttachmentInfo attachment() {
        return attachment;
    }

    public void setAttachment(AttachmentInfo attachment) {
        this.attachment = attachment;
    }

    public Map<String, Set<String>> reactions() {
        return Collections.unmodifiableMap(reactions);
    }

    public long mutationSeq() {
        return mutationSeq;
    }

    public String mutationActorUserId() {
        return mutationActorUserId;
    }

    public void edit(String newContent, long timestamp) {
        edit(newContent, timestamp, 0L, null);
    }

    public void edit(String newContent, long timestamp, long committedSeq, String actorUserId) {
        if (!deleted) {
            this.content = Objects.requireNonNull(newContent, "content must not be null");
            this.editedAt = timestamp;
            recordMutation(committedSeq, actorUserId);
        }
    }

    public void delete(long timestamp) {
        delete(timestamp, 0L, null);
    }

    public void delete(long timestamp, long committedSeq, String actorUserId) {
        this.deleted = true;
        recordMutation(committedSeq, actorUserId);
        this.content = "[Message deleted]";
        this.editedAt = timestamp;
        this.attachment = null;
        this.reactions.clear();
    }

    private void recordMutation(long committedSeq, String actorUserId) {
        if (committedSeq > seq && actorUserId != null && !actorUserId.isBlank()) {
            this.mutationSeq = committedSeq;
            this.mutationActorUserId = actorUserId;
        } else {
            this.mutationSeq = 0L;
            this.mutationActorUserId = null;
        }
    }

    public void addReaction(String emoji, String userId) {
        reactions.computeIfAbsent(emoji, k -> Collections.synchronizedSet(new LinkedHashSet<>())).add(userId);
    }

    public void removeReaction(String emoji, String userId) {
        Set<String> users = reactions.get(emoji);
        if (users != null) {
            users.remove(userId);
            if (users.isEmpty()) {
                reactions.remove(emoji);
            }
        }
    }

    public MessageSnapshot toSnapshot() {
        Map<String, List<String>> copiedReactions = new HashMap<>();
        reactions.forEach((k, v) -> copiedReactions.put(k, new ArrayList<>(v)));
        return new MessageSnapshot(
                messageId, conversationId, seq, senderUserId, clientMessageId,
                content, sentAt, editedAt, deleted, attachment, copiedReactions, replyToMessageId,
                mutationSeq, mutationActorUserId, originalSendDigest
        );
    }

    public record MessageSnapshot(
            UUID messageId,
            UUID conversationId,
            long seq,
            String senderUserId,
            String clientMessageId,
            String content,
            long sentAt,
            long editedAt,
            boolean deleted,
            AttachmentInfo attachment,
            Map<String, List<String>> reactions,
            UUID replyToMessageId,
            long mutationSeq,
            String mutationActorUserId,
            String originalSendDigest
    ) {
        public MessageSnapshot(UUID messageId, UUID conversationId, long seq, String senderUserId,
                               String clientMessageId, String content, long sentAt, long editedAt,
                               boolean deleted, AttachmentInfo attachment,
                               Map<String, List<String>> reactions, UUID replyToMessageId,
                               long mutationSeq, String mutationActorUserId) {
            this(messageId, conversationId, seq, senderUserId, clientMessageId, content, sentAt,
                    editedAt, deleted, attachment, reactions, replyToMessageId, mutationSeq, mutationActorUserId, null);
        }

        public MessageSnapshot(
                UUID messageId,
                UUID conversationId,
                long seq,
                String senderUserId,
                String clientMessageId,
                String content,
                long sentAt,
                long editedAt,
                boolean deleted,
                AttachmentInfo attachment,
                Map<String, List<String>> reactions,
                UUID replyToMessageId
        ) {
            this(messageId, conversationId, seq, senderUserId, clientMessageId, content, sentAt,
                    editedAt, deleted, attachment, reactions, replyToMessageId, 0L, null);
        }

        public MessageSnapshot(
                UUID messageId,
                UUID conversationId,
                long seq,
                String senderUserId,
                String clientMessageId,
                String content,
                long sentAt,
                long editedAt,
                boolean deleted,
                AttachmentInfo attachment,
                Map<String, List<String>> reactions
        ) {
            this(messageId, conversationId, seq, senderUserId, clientMessageId, content, sentAt, editedAt, deleted, attachment, reactions, null);
        }
    }
}
