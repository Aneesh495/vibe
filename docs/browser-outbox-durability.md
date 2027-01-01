# Browser outbox reload protection

A queued row, a durable local write, and a definitive server receipt are
three different observations. The messenger reads the active authenticated
storage's current pending count and durability state at sign-in and after
queue, settlement and durability events. An unavailable lock, failed read,
quota or invalid image cannot be displayed as durable storage. The warning
is intentionally conservative: some commands might still be in a previous
durable image, but the current queue is not confirmed recoverable. Keep the
tab open before retrying storage. It is not a server rejection.

Retry storage takes the same namespace mutation lock and reads the latest
validated image before saving the current queue. It preserves exact command
identities and payloads, does not start a transport request, and cannot
unblock an ambiguous network receipt. After a successful retry, the count
is saved locally but messages still await their original remote receipt.
No Web Locks means the browser remains memory-only. Transport connectivity
alone is not authentication or delivery; the banner makes no promise of a
commit merely upon reconnect.

Chromium controls use the actual SDK enqueue/retry path with no Web Locks
and an injected quota error, verify the pending receipt remains pending,
then reopen the synthetic storage namespace to check the same queued
record survives when persistence becomes available. No real account or
server is used by the fixture.
