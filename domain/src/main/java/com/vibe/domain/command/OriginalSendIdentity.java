package com.vibe.domain.command;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Stable original-send body identity, separate from a device-bound retry receipt.
 * This is a comparison digest, not a signature or a confidentiality mechanism.
 */
public final class OriginalSendIdentity {
    private static final UUID ZERO = new UUID(0L, 0L);
    private static final byte[] DOMAIN = "vibe-original-send-v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final String PREFIX = "v1:";

    private OriginalSendIdentity() {}

    public static String digest(SendMessageCommand command) {
        // Assigned/proposed IDs, wall time and device are validated separately
        // as appropriate; all actual original content fields stay in the body.
        var canonical = new SendMessageCommand(ZERO, 0L, command.callerUserId(), "",
                command.clientMessageId(), ZERO, command.conversationId(), command.content(),
                command.attachment(), command.replyToMessageId());
        try {
            var sha256 = MessageDigest.getInstance("SHA-256");
            sha256.update(DOMAIN);
            sha256.update(canonical.encode());
            return PREFIX + HexFormat.of().formatHex(sha256.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Required SHA-256 digest unavailable", impossible);
        }
    }

    public static boolean isCanonical(String digest) {
        if (digest == null || digest.length() != PREFIX.length() + 64 || !digest.startsWith(PREFIX)) {
            return false;
        }
        for (int i = PREFIX.length(); i < digest.length(); i++) {
            char ch = digest.charAt(i);
            if (!(ch >= '0' && ch <= '9') && !(ch >= 'a' && ch <= 'f')) return false;
        }
        return true;
    }
}
