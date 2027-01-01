# Reply identifiers and offline delivery

The Java SEND_MESSAGE domain body appends an attachment presence byte and a reply presence byte after content. A present reply is exactly sixteen UUID bytes. A queued message is replayed byte-for-byte with the same client message identity; its reply target is reconstructed from the validated payload, not an editable display field. Receipt and conversation-event processing preserve the same target and reject conflicting message identity or payload.

MESSAGE_SENT event bodies use the same presence layout; legacy Java events may omit the final reply flag. Validate complete attachment metadata before reading the optional reply; malformed or trailing bytes must not create an acknowledged message. This SDK pass does not implement attachment uploads, change server authorization, or expose a payment-like side effect. The server remains authoritative for whether a reply target exists in the same conversation.

Tests exercise exact Java wire bytes, account-scoped restoration, retries, reply metadata before and after the correlated receipt, malformed flags, and legacy events. Browser composer enablement is a separate integration step.
