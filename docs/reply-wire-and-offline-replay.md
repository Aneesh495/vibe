# Reply identifiers and offline delivery

The Java SEND_MESSAGE domain body appends an attachment presence byte and a reply presence byte after content. A present reply is exactly sixteen UUID bytes. A queued message is replayed byte-for-byte with the same client message identity; its reply target is reconstructed from the validated payload, not an editable display field. Receipt and conversation-event processing preserve the same target and reject conflicting message identity or payload.

MESSAGE_SENT event bodies use the same presence layout; legacy Java events may omit the final reply flag. Validate complete attachment metadata before reading the optional reply; malformed or unnegotiated trailing bytes must not create an acknowledged message. This SDK pass does not implement attachment uploads, change server authorization, or expose a payment-like side effect. The server remains authoritative for whether a reply target exists in the same conversation.

Tests exercise exact Java wire bytes, account-scoped restoration, retries, reply metadata before and after the correlated receipt, malformed flags, and legacy events. Browser composer enablement is a separate integration step.

## Negotiated replay content

Capability `0x800` permits an extension exclusively on a replayed MESSAGE_SENT body: after the complete reply flag and optional UUID, append the bounded CONTENT_SNAPSHOT_RESULT payload bytes (without its separate frame header). A regular send or an unavailable/legacy/oversize mutation has no extension. The existing Java SDK does not negotiate this bit. The server captures the send and mutation projection under the same domain monitor and enqueues one frame, so an admitted send cannot lose a second, independent metadata frame. This is not a new delivery sequence; the ACK is still the original send sequence, not the mutation version or snapshot watermark.

The TypeScript client accepts the extension only on a current negotiated authenticated socket. It checks conversation, original message/sender/reply identity, send sequence, actor, content and deletion flag, and applies the version through the existing mutation reducer before exposing the row or acknowledging the send. A stale projection cannot overwrite a newer local mutation, and a conflicting equal version fails closed. The original message identity is unchanged. Older wire bodies remain strict; no snapshot is inferred from a placeholder text or wall clock. A legacy or oversize mutation is still outside this metadata guarantee. Real TCP acceptance verifies native server wire bytes; SDK and browser fixtures exercise decoding and rendering, not live browser-to-TCP integration.

## Versioned page rows

A client must request all three capabilities: replay content (`0x800`), replay pages
(`0x1000`), and replay page identity (`0x2000`). The server grants the new bit only
with both prerequisites. Existing page clients keep their original event frames.

With the new capability, each row is a correlated `REPLAY_PAGE_ROW` frame (`0x14`).
The payload is big-endian: one version byte (1), a u32 byte count and canonical
MESSAGE_SENT event payload, a u32 byte count and optional standalone content snapshot
payload, then one digest presence byte (0 or 1). A present digest is exactly 32 SHA-256
bytes representing the stored `v1:` original-send comparison identity. No trailing
bytes are permitted. The final page receipt uses the existing frame and bounds.

The send body exposes the current presentation; the digest, when available, comes
from the original accepted send, never from edited or deleted text. It is provided
only to that message's authenticated sender, who can use it for their own outbox
comparison. Other recipients and historical rows without an original digest receive
the explicit absent marker, not a guessed identity. The digest is not a signature
or proof of authorization, and it may reveal information about low-entropy original
content if exposed to unintended parties. It must not be treated as public data.

The row validates the associated snapshot's conversation, assigned message ID,
send sequence, sender, reply ID and edited presentation. A newly generated replay
event UUID is not a durable message identity; use the assigned message and send
sequence. The terminal receipt describes bounded send-history coverage, not a
delivered acknowledgement. Neither queue admission nor a page receipt advances
the session's delivered cursor.

This server wire increment does not enable SDK page negotiation or transactional
client catch-up. The native loopback test checks edited and deleted sender rows,
recipient digest omission, capability prerequisites and unchanged cursor semantics.
