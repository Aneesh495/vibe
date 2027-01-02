# Vibe Delivery Guarantees and Message Semantics

This document defines the formal delivery guarantees, ordering semantics, acknowledgment lifecycle, and failure recovery protocols enforced by Vibe.

```mermaid
sequenceDiagram
    autonumber
    participant Alice as Alice (Client A)
    participant Server as Vibe Server (NIO + DeliveryEngine)
    participant Storage as Durability (WAL / Raft)
    participant Bob as Bob (Client B)

    Alice->>Server: COMMAND (SEND_MESSAGE, clientMessageId: m-42)
    Note over Server: Check Auth, Member, Block Status
    Server->>Storage: executeCommand(SendMessageCommand)
    Storage->>Storage: fsync WAL / Replicate Quorum
    Storage-->>Server: Durable Commit (assignedSeq: 101)
    Server-->>Alice: COMMAND_RESULT (Success, assignedSeq: 101)
    Note over Alice: Status updated to COMMITTED (✓)

    Server->>Server: Route to Conversation DeliveryLane
    Server->>Bob: CONVERSATION_EVENT (seqNumber: 101)
    Bob-->>Server: ACKNOWLEDGE (seqNumber: 101)
    Note over Server: Update Bob's Session Cursor to 101
    Server->>Alice: CONVERSATION_EVENT (ACK_RECEIPT by Bob)
    Note over Alice: Status updated to DELIVERED (✓✓)
```

## 1. Core Guarantees Summary

| Guarantee | Mechanism | Scope |
| :--- | :--- | :--- |
| **Monotonic Total Ordering** | 64-bit sequence counter per conversation | Scoped to each conversation lane |
| **At-Least-Once Delivery** | Persistent outbox + cursor replay resumption | End-to-end between client and cluster |
| **Idempotent Deduplication** | `IdempotencyKey(userId, deviceId, clientMessageId)` | Server-side commit log and in-memory cache |
| **Durability Pre-condition** | Disk fsync (WAL) or Majority Quorum commit (Raft) | Required before `COMMAND_RESULT` acknowledgment |
| **Multi-Device Sync** | Broadcast fanout across all active user sessions | All devices registered to the same `userId` |
| **Bounded Queue Protection** | Max 2048 frames or 4 MiB per session | Backpressure drop for signals; cursor eviction for slow consumers |

## 2. Message Lifecycle Phases

1. **Tentative Local Enqueue (`PENDING_OUTBOX`)**:
   When a user clicks send or presses Enter, the SDK records the message in local SQLite with status `PENDING_OUTBOX` and an immutable `clientMessageId`. The UI renders the message immediately with a pending clock icon (`⏳`).
2. **Durable Cluster Commit (`COMMITTED`)**:
   The frame is transmitted over the multiplexed socket. The server verifies caller authorization, checks membership and block lists, and commits the mutation to the durability engine. Only after the WAL segment fsync finishes or Raft consensus succeeds is `COMMAND_RESULT` returned to the sender. The sender updates status to `COMMITTED` (`✓`).
3. **Monotonic Lane Fanout (`DELIVERED`)**:
   The `DeliveryEngine` hashes the conversation ID to select a dedicated `DeliveryLane`. The message is delivered in exact sequential order to all active recipient sessions. When the recipient acknowledges receipt via `ACKNOWLEDGE`, the server updates the recipient's cursor and notifies the sender, who updates the message to `DELIVERED` (`✓✓`).
4. **Read Receipt (`READ`)**:
   When the recipient displays the message in the foreground, a `READ_RECEIPT` event is dispatched. The sender updates the message icon to colored double checkmarks.

## 3. Idempotency and Retries

Network sockets can drop after the server commits a message but before the client receives the acknowledgment frame.
- **Client Behavior**: When the client reconnects, its outbox drainer retransmits unacknowledged `PENDING_OUTBOX` items carrying their original `clientMessageId`.
- **Server Behavior**: The `DomainStateMachine` tracks a bounded LRU cache of recently committed idempotency keys:
  ```java
  public record IdempotencyKey(String userId, String deviceId, String clientMessageId) {}
  ```
  If an incoming command matches an existing key with identical content hash, the server immediately returns the previously assigned sequence number and success payload without re-executing state mutation or duplicating fanout.
- **Conflict Detection**: If a client reuses an idempotency key with different payload content, the server rejects the command with `ErrorCode.DOMAIN_IDEMPOTENCY_CONFLICT` to protect history integrity.

## 4. Replay and Resumption Protocol

When a client reconnects after an outage or slow-consumer eviction:
1. The client authenticates (or resumes its session token), then sends a `SUBSCRIBE` frame with its last known per-conversation sequence and requested page size.
2. The domain query checks current membership and the history policy under the state-machine mutation monitor. A FROM_JOIN member with an unknown legacy join sequence cannot read history; otherwise the lower bound is the later of the requested sequence and its committed join sequence. The original send sequence, not a later mutation, determines visibility. A blocked original sender is omitted, consistent with the selected-content and search policy.
3. The per-conversation ordered send index seeks the inclusive lower bound, visits existing entries in ascending sequence order, and stops after the requested number of **visible** messages. No absent sequence number is enumerated. With n indexed sends and v visited entries, ordered seek and iteration are expected O(log n + v) work with O(page size) result storage; hidden entries can increase v. The signed maximum cursor has no successor, so it replays no messages rather than wrapping.
4. The wire reconstructs each selected message from its original send identity and current content, then advances the session delivery cursor only after the transport accepts that send into its queue. This is admission, not a remote client acknowledgment. A rejected durable enqueue terminates the session and stops replay; no higher sequence on that session can hide the rejected position. This is not a durable replay of every intervening mutation or membership event. Selected reaction and content snapshots have their own bounded authority rules and do not advance the delivery cursor.

The authorization decision is made at the domain read; this does not assert that a later membership change revokes already selected or queued bytes. The live conversation lane obtains its audience at fanout time from the same state monitor. For a send, edit, deletion, or reaction change, the original parent send sequence and original sender govern history visibility and blocking. A mutation's later sequence does not grant access to an older parent. Non-message control events retain their existing membership audience. Each accepted durable enqueue advances only that session's admission cursor; a refusal terminates that session, leaving other eligible sessions unaffected. Native tests verify prejoin/postjoin, rejoin, blocked sender, visible page limit, authenticated TCP subscription and sparse high sequence without a hard-coded epoch cap.

### Reply identity during recovery and replay

The durable message snapshot contains the original message UUID and optional reply-to message UUID. Restoring a snapshot copies both, including a null reply for an ordinary or legacy message. WAL recovery preserves later reply commands through the same state-machine path. When delivery reconstructs a committed message for cursor-based resumption, the wire event carries that same reply UUID rather than synthesizing a new or absent parent link. The resumed event identity is separate from the durable message identity. The native local-durability test writes a parent and reply before a snapshot and another reply after it, restarts against the real WAL, and checks exact UUIDs, order, content, and both reply edges. The delivery test decodes resumed wire payloads and checks their parent link. This guarantee concerns authoritative server recovery and delivery; it does not establish desktop reply-link storage or rendering.

## Local transport reservations and completion

A live session reserves one frame and its full encoded size before
submitting it to its transport. The synchronized reservation boundary
checks both 2,048 pending frames and 4 MiB of pending bytes; concurrent
producers cannot reserve past either limit. The reservation is released
once after an admitted frame is successfully drained or immediately if
admission fails. A single atomic release guard handles synchronous
transport completion without a double decrement. A transient signal
may be discarded when the budget is exhausted. A durable frame that
cannot reserve capacity terminates the session so the peer can reconnect
using its last independently acknowledged cursor.

On raw TCP, the transport retains the encoded frame until all bytes are
written. On TLS the plaintext can be consumed while ciphertext remains;
a zero socket write preserves the encrypted suffix and keeps the same
frame outstanding until it is flushed. Netty WebSocket release follows
the actual successful write promise; a failed promise closes the
connection instead of reporting a successful drain. These local
completion signals do not prove remote receipt, processing, durable
storage or a cumulative replay acknowledgment. A connection closed with
abandoned frames cannot report them as successfully drained. Legacy
adapters without completion awareness conservatively retain reservations
rather than inventing acknowledgments.

Native coverage includes 2,080 sequential raw TCP deliveries with each
response received before the next request, crossing the former erroneous
lifetime threshold; an independent real JSSE record partially written
to a controlled 17-byte sink and then resumed; and byte-bound/failed
admission checks. Concurrent reservations, inline callback release, and
a deferred/failing Netty promise exercise the distinct state boundaries
without treating the embedded channel as network throughput evidence.
