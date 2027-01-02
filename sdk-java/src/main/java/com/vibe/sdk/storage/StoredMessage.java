package com.vibe.sdk.storage;

import java.util.UUID;

public record StoredMessage(
        UUID messageId,
        UUID conversationId,
        String senderId,
        long seqNumber,
        String content,
        long timestamp,
        MessageDeliveryStatus status,
        UUID attachmentId,
        String attachmentName,
        long attachmentSize,
        UUID replyToMessageId,
        boolean replyIdentityKnown
) {
    public StoredMessage {
        if (!replyIdentityKnown && replyToMessageId != null)
            throw new IllegalArgumentException("Unknown reply identity cannot contain a parent");
    }

    /** Legacy construction: the reply envelope was not recorded. */
    public StoredMessage(UUID messageId, UUID conversationId, String senderId, long seqNumber,
                         String content, long timestamp, MessageDeliveryStatus status,
                         UUID attachmentId, String attachmentName, long attachmentSize) {
        this(messageId,conversationId,senderId,seqNumber,content,timestamp,status,
                attachmentId,attachmentName,attachmentSize,null,false);
    }

    /** A received or locally accepted send explicitly supplies its reply identity. */
    public StoredMessage withReplyIdentity(UUID parent) {
        return new StoredMessage(messageId,conversationId,senderId,seqNumber,content,timestamp,status,
                attachmentId,attachmentName,attachmentSize,parent,true);
    }
}
