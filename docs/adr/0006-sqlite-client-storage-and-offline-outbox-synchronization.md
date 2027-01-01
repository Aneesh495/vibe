# ADR 0006: SQLite Client Storage and Offline Outbox Synchronization

## Status
Accepted

## Context
Social messengers frequently encounter intermittent connectivity, network transitions, and temporary server restarts. A modern client must:
1. Allow immediate UI rendering from local persistent cache without blocking on network round-trips.
2. Accept user messages while offline, queuing them persistently.
3. Automatically drain the offline queue upon reconnection while preserving ordering and handling server idempotency.

## Decision
We implemented a local persistent storage engine for the Java SDK (`SqliteClientStorage`) backed by SQLite JDBC and a browser storage adapter for the TypeScript SDK.

```mermaid
sequenceDiagram
    participant UI as Desktop UI / React Web
    participant SDK as VibeClient
    participant Storage as SQLite / LocalStorage
    participant Outbox as Persistent Outbox
    participant Server as Vibe Cluster

    UI->>SDK: sendMessage("Hello while offline")
    SDK->>Storage: begin transaction
    SDK->>Storage: insertMessage(status: PENDING_OUTBOX)
    SDK->>Outbox: enqueueOutbox(clientMessageId: m-123)
    SDK->>Storage: commit transaction
    UI-->>UI: Render message with clock icon (⏳)

    Note over SDK,Server: Network Connection Re-established!
    SDK->>Server: Handshake + Resume(cursor)
    Server-->>SDK: Handshake ACK
    SDK->>Outbox: drainOutbox()
    Outbox->>Server: Send COMMAND (SEND_MESSAGE, clientMessageId: m-123)
    Server-->>SDK: COMMAND_RESULT (Success, assignedSeq: 42)
    SDK->>Storage: begin transaction
    SDK->>Storage: updateMessageStatus(COMMITTED)
    SDK->>Outbox: removeOutbox(m-123)
    SDK->>Storage: commit transaction
    UI-->>UI: Update message with single checkmark (✓)
```

### Technical Design
- **Local SQLite Schema**:
  - `conversations`: metadata, type, title, last acknowledged sequence.
  - `messages`: messageId, conversationId, sender, content, delivery status, timestamp, attachment metadata.
  - `outbox`: serialized command payloads, retry counts, and creation timestamps.
  - `outbox_enqueue_order`: durable SQLite acceptance-order keys, assigned atomically by the outbox insert trigger.
  - `contacts`: contact graph, friend request status, block state.
- **Delivery States**:
  - `PENDING_OUTBOX`: queued locally; not yet acknowledged by server.
  - `COMMITTED`: persisted to server WAL or Raft log.
  - `DELIVERED`: confirmed received by target recipient session.
  - `READ`: confirmed rendered by recipient.
  - `FAILED`: definitive rejection by the server. Transport failures and durability timeouts retain the original pending command.
- **Idempotency Tagging**: Every outbox item retains its immutable `clientMessageId`. If network ACK is lost after server commit, retransmissions match server deduplication caches without double-posting.

## Consequences
- Positive: Immediate UI response after successful local persistence; a rejected SQLite write cannot publish the message or leave a new phantom row.
- Limit: SQLite WAL with `synchronous=NORMAL` provides transactional consistency, not a guarantee that every preceding commit survives power loss. Network results and local state are separate; if resolution fails after a server reply, the same command remains queued for retry.
- Positive: Clear visual status indicators reflecting real distributed delivery phases.

## Java transaction boundaries

For a newly generated send identity, the cache row and exact encoded command are inserted in one SQLite transaction by `persistPendingMessage`. The command's message identifier, conversation, sender, content and attachment summary must match the cache row. An identical pending retry is a no-op; a conflicting identity is rejected. Only a committed local transaction permits the direct send or an offline-queued success result.

The background worker validates the queued command against the corresponding local row before sending. Both direct and background command results use `resolveQueuedMessage`: an explicit success commits the pending status, a definitive rejection marks it failed, and the matching command is consumed atomically. A previously delivered/read state is not downgraded by a later result. An already consumed command is a no-op. Transport failures retain the original bytes, including the client message ID. The transaction is serialized on the storage connection; neither a separate message write nor an independent queue delete is a sufficient commit boundary.

The local transaction establishes `message pending iff paired with an outbox item` for newly queued requests until authoritative delivery may advance status while retaining the item. This is not a distributed exactly-once guarantee; server deduplication and authenticated reconnection must also hold. Competing direct/drain sends and complete restart/session-generation reconciliation remain separate concerns. The Java client now opens account/server/device-scoped databases rather than the legacy device-only database. No existing legacy inconsistency is silently repaired by this change.

Regression coverage uses a real SQLite insert trigger and a loopback Java server to show failed local persistence cannot produce a server event. Storage tests also force failure of the queue deletion after the status update, reopen the database, and verify exact retained payload and independent queued items before a successful terminal transition.

## Authenticated Java cache boundaries and offline enqueue

The client selects a database only after an authenticated server result
identifies the account. Its name is a SHA-256 digest of length-prefixed
host, port, TLS mode, device ID and verified user ID. This is a namespace,
not encryption or an authorization credential. The previous device-only
database is left untouched because its account ownership cannot be inferred.
A different server or account receives a different cache and outbox.

A live transport is not equivalent to an authenticated session. Successful
login/resume binds the returned account to that exact connection. A
transport drop retains the last verified local account, but an explicit
logout, rejected authentication or rejected resume removes local send
authority. Switching users requires logout and a fresh connection; an
overlapping authentication is rejected. An offline `sendMessage` reports
a local-only success (assigned sequence and committed timestamp both zero)
only after the paired SQLite transaction succeeds. No command is sent
until its original account session is authenticated. Other mutating APIs
remain online-only.

Other direct command completions and ordered outbox delivery retain their original storage
handle. The drain verifies the encoded caller/device/command identity and
checks the bound session before sending. The desktop cache models discard
prior account selections and ignore scheduled refreshes from a different
client/account. This prevents the Java cache from exposing another account's
local rows merely because the same device directory is reused.

The native loopback tests exercise a disconnected but previously authenticated
client, sequential distinct users sharing a device directory, and an explicit
rejected login. Offline persistence is checked by reopening the exact account
database, with logout refusing another enqueue. These tests do not establish
encrypted storage, cross-process single-owner delivery, loss of a real server
ACK with restart recovery, or complete exactly-once guarantees.

A transport stop must close physical channels, not merely the selector.
The reactor now finishes accepted mailbox tasks and closes registered
connections when its loop terminates; a connection close action whose
reactor refuses further tasks releases the socket directly. The offline
integration test shuts down the real loopback server and waits for the
client's peer connection to close before attempting local enqueue.

### Sequence-bearing receipts and restart reconciliation

A successful SEND_MESSAGE result carries the assigned server sequence and the original message identifier. The Java client validates that receipt against its immutable outbox envelope. Within the same SQLite transaction it records the assigned sequence, applies the allowed status transition and removes that exact outbox item. A conflicting identity/sequence or a failed local transaction retains the queued command; a previously delivered status is not downgraded. A receipt does not advance the conversation replay frontier: it proves one message, not that every earlier event has reached the cache.

The loopback integration fixture forwards the actual protocol to a standalone server, removes a real success result and suppresses the corresponding event, then closes the socket. A new server reconstructs its WAL and a new client reauthenticates using the same device and account-scoped database. The retry uses byte-identical command content and the same client/message identifiers; server history retains one original message and the subsequent distinct message receives a strictly later sequence (receipt events may occupy intervening positions). A second fixture delivers the authoritative result without fanout and checks that SQLite still records the sequence. This is bounded standalone restart evidence, not a claim of transparent token resume, replicated crash atomicity, device-loss recovery or general exactly-once delivery.

### Composer submission boundary

A local submission receipt is returned only after the pending message row and exact encoded outbox command are durably accepted together. It carries the original message UUID and a separate future for the delivery result. An offline result with sequence zero is an acknowledgment of local queuing, not server commitment. Once the local transaction succeeds, a disconnect, lost response, or later server result cannot make the submitted draft an unsaved draft again; the persisted row/outbox owns its delivery state. An expected account store binds a prepared desktop draft to its original local account before any write. The desktop preserves text and staged metadata on local failure, clears the matching draft only after local acceptance, immediately refreshes the pending message, and scopes later result callbacks to the original client, account store, conversation and latest displayed submission. A native headless Swing test uses real SQLite trigger rejection, a real authenticated connection, and an offline retry carrying the original reply UUID. This does not claim complete background outbox settlement notifications or that every ambiguous server response is retryable.

### Uncertain durability results

A `DURABILITY_TIMEOUT` result is not evidence that a message failed to commit.
The client validates the existing queued identity without deleting or
downgrading it, leaves the exact command available for authenticated
reconnection, and reports that delivery remains unconfirmed. A background
drain stops upon this response rather than retrying continuously on the same
connection. An explicit domain rejection remains terminal. A later successful
receipt must still carry the matching message ID and positive assigned
sequence before settling the SQLite transaction.

The TCP regression intercepts one genuine standalone server success and
substitutes a timeout result while suppressing the corresponding event for
that connection. Reauthentication must replay the original bytes and return
the original successful receipt, not create another server message. This
tests client behavior when an outcome is uncertain, not a real durability
failure or replicated crash atomicity. Automatic retries of other error
classes and recovery without reconnection are separate concerns.

### Local settlement notifications

A terminal result produces a settlement notification only after the atomic
SQLite transaction has committed and consumed a previously outstanding
command. A timeout, duplicate receipt, or failed transaction does not
produce that notification. The SDK retains the original immutable session
for storage and only notifies listeners while that session remains current.
The desktop refreshes on the Swing event thread, rechecking the source
client and authenticated account before touching its current models.
Conversation event delivery and receipt settlement are independent signals:
a held response fixture suppresses fanout, displays a durable pending row,
and then releases the actual server receipt. The selected desktop row
must advance to the assigned committed sequence without a manual reload.

### Durable replay order independent of clock adjustments

For new queued commands, an SQLite insert trigger creates an immutable
`INTEGER PRIMARY KEY AUTOINCREMENT` order key in the same database
statement. The key's foreign key cascades when its command is removed;
retry updates do not insert another key. The drain sorts by this explicit
local acceptance sequence, rather than by user-adjustable wall-clock time
or a mutable implicit rowid. The sequence survives close, reopen, and
VACUUM. It orders accepted pending records. The single delivery owner described
below uses this order for both online submissions and offline replay.

Migration creates the order table, assigns existing entries in their
previous creation-time order with rowid as a deterministic tie breaker,
and installs the insert trigger in one local transaction. A new acceptance
is appended after those older entries even if its timestamp moves backwards.
An established queue missing a sequence is not silently reconstructed:
read and reopen fail closed and retain the original command bytes.
Native SQLite regressions exercise clock rollback, ties, duplicate retry,
removal, VACUUM, migration and the missing-order failure path.


### Single delivery owner across online and offline submissions

Online sends no longer bypass the durable queue. One SDK worker retrieves
pending commands in the SQLite acceptance order and awaits the result of
each head before publishing the next. It validates the original caller,
device, command identity and matching local row. A local transaction failure
cannot publish an item. A prospective online receipt future is registered
before the local transaction, so a running worker cannot settle a newly
visible row before its submitter has a receipt slot. Failed transactions
discard those unpublished receipt slots. The receipt slot's atomic handoff
ensures that a local deferral cannot replace an already claimed transport
result even if a disconnect races publication of the acceptance wake. Local acceptance is still reported
with sequence zero when delivery is deferred.

The worker is bound to both the immutable account session and the current
authentication generation. A disconnect, logout or new authentication
invalidates the old generation; a stale worker cannot dispatch a command
on the newly authenticated socket. On uncertainty, connection failure or
local settlement failure, the exact durable head remains in place. The
current authentication generation is blocked, and later queued online
submissions receive only local acceptance. A new acceptance cannot
unblock the unresolved head. A fresh authentication triggers the
ordered recovery, including when its notification races the previous
worker's release. Terminal domain rejection consumes the head and permits
the next item. For an authoritative result whose local settlement fails,
the submitter still receives that result, but the queued head blocks later
dispatch until reconciliation. Receipt continuations are completed away
from the worker so application code cannot block it by submitting another
message and awaiting its result.

The TCP fixture withholds the real first receipt while the independent
request relay observes whether any second send is emitted. It also
substitutes an uncertain response after a real commit and verifies that a
new accepted message remains local, followed by exact-byte head replay and
then tail delivery after reauthentication. These properties apply to a
single SDK instance and account/device store. They are not a cross-process
lease, distributed FIFO guarantee, or general exactly-once claim.

### Browser delivery after uncertain settlement

The TypeScript SDK has its own ordered outbox and one active drain per
authentication generation. If the head returns an ambiguous or malformed
result, the transport rejects, or a previously durable command cannot be
removed from storage, the generation is blocked. Further submissions still
enqueue locally but cannot retry the head or publish their own command.
Only new authenticated state permits the exact head to be reconciled before
the later entries. The blocking marker belongs to the original generation
and storage instance; a late response cannot disable a different account.
Normal success and terminal rejection consume the head and continue the
drain. Browser storage can fail independently; memory-only acceptance does
not imply reload durability.

The native TypeScript regression exercises transport rejection, malformed
receipts and failed durable removal. It compares command bytes, reloads the
persistent queue, reauthenticates and checks both committed sequence numbers.
This uses a controlled transport and storage fixture, not a cross-tab lease
or a guarantee about every server crash or browser storage implementation.

### Java settlement listener isolation

Settlement notifications are dispatched in local settlement order by a
separate single-thread executor. The delivery owner never waits for
application listener code: a listener may enqueue another online send and
wait for its receipt without blocking delivery. Each task captures the
original account session and listeners and rechecks the current session
before invoking them. Removed listeners are skipped. Closing the client
can discard queued notifications but cannot undo a successful SQLite
settlement; application callbacks are notifications rather than a durable
event stream. A slow callback can delay subsequent notifications, not the
message delivery worker. The real loopback integration regression awaits a
nested send inside the first settlement listener and checks that both
messages have distinct committed sequences and that the queue is empty.
