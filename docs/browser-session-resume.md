# Reauthentication and queued command ownership

A WebSocket OPEN transition does not authorize commands. CLOSED revokes
remote authentication immediately but retains the already known account's
local storage and exact pending bytes. On a new socket, the client checks
the correlated HANDSHAKE_ACK before attempting token authentication. It
accepts only the original user ID on the same connection generation and
storage scope. Pending commands remain untouched until that authentication
succeeds; then subscriptions are restored (malformed optional cached conversation identifiers are skipped) and the existing drain protocol
reconciles them using their original identities.

A rejected or foreign token response is never allowed to select an account
or consume the queue. Keep the local account available for a password
retry on the already negotiated socket. The messenger offers same-account
reauthentication without reloading a tab-only queue. The password is
transient and not persisted; token stays in the SDK's private session
memory, not browser storage. Explicit login and disconnect invalidate a
pending token resume so a late old response cannot authenticate a new
account or dispatch its commands.

Native SDK fixtures exercise exact wire bytes through CLOSE→OPEN→handshake
→token authentication, wrong-account token response and password recovery,
and a late token response after explicit account switch. Chromium exercises
the password fallback for a memory-only pending message and the original
correlated receipt; it does not represent a live production server.
