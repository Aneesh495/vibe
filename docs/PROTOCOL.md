# Vibe Wire Protocol Specification (v1.0)

## 1. Overview & Transport Semantics

The Vibe Wire Protocol is a low-latency, binary, length-prefixed, multiplexed frame protocol designed for high-concurrency TCP transports with non-blocking Java NIO selectors and TLS 1.3 encryption.

### Core Properties
- **Byte Order**: Network Byte Order (Big-Endian) for all numeric fields.
- **Fixed Header Size**: 24 bytes.
- **Maximum Frame Length**: 16,777,216 bytes (16 MiB). Typical control frames are < 1 KiB; large file attachments are transferred via segmented `ATTACHMENT_CHUNK` frames (64 KiB chunks).
- **Transport Independence**: Transmitted natively over raw TCP with TLS via JSSE `SSLEngine` or over WebSocket binary frames via the server's WebSocket bridge.
- **Zero-Allocation Decoding**: Header verification, magic check, and payload length bounds checking happen before payload memory allocation.

---

## 2. Binary Frame Structure

Every frame consists of a fixed 24-byte header followed by a variable-length payload:

```
 0                   1                   2                   3
 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                       Magic: "VIBE"                           | (4 bytes: 0x56, 0x49, 0x42, 0x45)
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|    Version    |  MessageType  |             Flags             | (1 byte, 1 byte, 2 bytes)
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                                                               |
+                    Correlation ID (int64)                     + (8 bytes)
|                                                               |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                         Payload Length                        | (4 bytes, uint32, max 16 MiB)
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                           Header CRC                          | (4 bytes, CRC32C over first 20 bytes)
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                                                               |
+                     Payload Data (N bytes)                    + (0 to 16,777,216 bytes)
|                                                               |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
```

### 2.1 Header Field Definitions

| Field | Type | Size | Description |
|---|---|---|---|
| `Magic` | `byte[4]` | 4 B | Constant ASCII `"VIBE"` (`0x56494245`). Frames not starting with this magic are rejected and the channel is terminated. |
| `Version` | `uint8` | 1 B | Protocol major version. Currently `0x01`. Unsupported versions result in `PROTOCOL_UNSUPPORTED_VERSION` error. |
| `MessageType` | `uint8` | 1 B | Frame type code (see Section 3). |
| `Flags` | `uint16` | 2 B | Bitmask flags modifying frame semantics (see Section 2.2). |
| `CorrelationId` | `int64` | 8 B | Monotonically increasing identifier set by sender for asynchronous request/response matching. Server events set this to `0` or event ID. |
| `PayloadLength`| `uint32`| 4 B | Byte length of following payload data ($0 \le L \le 16\text{ MiB}$). Strictly validated against memory limits before allocation. |
| `HeaderCRC` | `uint32`| 4 B | Castagnoli CRC32C calculated across the first 20 bytes of this header. Protects against TCP buffer corruption. |

### 2.2 Header Flags Bitmask

| Bit | Hex Value | Name | Semantic |
|---|---|---|---|
| 0 | `0x0001` | `FLAG_COMPRESSED` | Payload compressed with Zstandard (Zstd). |
| 1 | `0x0002` | `FLAG_ENCRYPTED` | Payload contains end-to-end encrypted envelope. |
| 2 | `0x0004` | `FLAG_LAST_CHUNK` | Marks the terminal chunk in a chunked streaming transfer. |
| 3 | `0x0008` | `FLAG_URGENT` | Bypasses normal consumer queue prioritization (e.g., disconnection warning, quorum alert). |
| 4 | `0x0010` | `FLAG_ONE_WAY` | Fire-and-forget: receiver must not emit a `COMMAND_RESULT`. |
| 5 | `0x0020` | `FLAG_RESUMABLE` | Event stream carries persistent durable sequence for resumption. |
| 6 | `0x0040` | `FLAG_SYNC` | Request requires synchronous durability commit acknowledgment before returning. |
| 7..15 | `0xFF80` | `RESERVED` | Reserved for future revisions; must be initialized to 0. |

---

## 3. Frame Types (`MessageType`)

| Code | Identifier | Direction | Purpose |
|---|---|---|---|
| `0x01` | `HANDSHAKE` | Client $\to$ Server | Initial protocol negotiation, client capabilities, cipher suites, device ID. |
| `0x02` | `HANDSHAKE_ACK` | Server $\to$ Client | Server protocol acceptance, session salt, server timestamp, heartbeat interval. |
| `0x03` | `AUTHENTICATE` | Client $\to$ Server | Login with credentials or token (Argon2 / BCrypt / Session JWT). |
| `0x04` | `AUTH_RESULT` | Server $\to$ Client | Authentication success with user identity, auth token, and device binding, or failure code. |
| `0x05` | `TOKEN_REFRESH` | Client $\leftrightarrow$ Server | Re-issuance of session credentials without dropping the socket. |
| `0x06` | `COMMAND` | Client $\to$ Server | Mutating or query command (send message, create group, block user, etc.). |
| `0x07` | `COMMAND_RESULT` | Server $\to$ Client | Result of command execution with committed sequence number and status. |
| `0x08` | `SUBSCRIBE` | Client $\to$ Server | Subscribe to conversation event stream starting at `lastKnownSeq`. |
| `0x09` | `CONVERSATION_EVENT`| Server $\to$ Client | Durable event fanout (new message, reaction, edit, member change). |
| `0x0A` | `ACKNOWLEDGE` | Client $\to$ Server | Delivery confirmation (`DELIVERED`) or read receipt (`READ`) with sequence cursor. |
| `0x0B` | `RESUME` | Client $\to$ Server | Reconnection request carrying session token and outbox replay cursor. |
| `0x0C` | `HEARTBEAT` | Client $\leftrightarrow$ Server | Periodic ping/pong frame for liveness and dead-peer detection. |
| `0x0D` | `ATTACHMENT_CHUNK`| Client $\leftrightarrow$ Server | Chunked byte streaming for file attachments. |
| `0x0E` | `CANCEL` | Client $\leftrightarrow$ Server | Cancellation of in-flight command or ongoing attachment stream. |
| `0x0F` | `ERROR` | Client $\leftrightarrow$ Server | Explicit typed protocol, authorization, durability, or business error. |
| `0x10` | `CONTENT_SNAPSHOT_REQUEST` | Client → Server | Query one previously known message. |
| `0x11` | `CONTENT_SNAPSHOT_RESULT` | Server → Client | Correlated current mutation state, not event replay. |

---

## 4. Connection Lifecycle & State Transitions

```mermaid
stateDiagram-v2
    [*] --> DISCONNECTED
    DISCONNECTED --> HANDSHAKING: TCP Connect / TLS Handshake
    HANDSHAKING --> AUTHENTICATING: HANDSHAKE_ACK received
    AUTHENTICATING --> ESTABLISHED: AUTH_RESULT (Success)
    AUTHENTICATING --> DISCONNECTED: AUTH_RESULT (Failure) / ERROR
    
    state ESTABLISHED {
        [*] --> ACTIVE
        ACTIVE --> STREAMING_ATTACHMENT: ATTACHMENT_CHUNK sent/recv
        STREAMING_ATTACHMENT --> ACTIVE: FLAG_LAST_CHUNK
        ACTIVE --> AWAITING_RESUME: Transient socket blip / reconnect
        AWAITING_RESUME --> ACTIVE: RESUME validated
    }
    
    ESTABLISHED --> CLOSING: CANCEL / ERROR / Timeout
    CLOSING --> DISCONNECTED: TLS close_notify / TCP FIN
    DISCONNECTED --> [*]
```

### State Invariants
1. **Unauthenticated Isolation**: Prior to receiving a successful `AUTH_RESULT`, the server reactor will immediately drop the connection if any `COMMAND`, `SUBSCRIBE`, `ACKNOWLEDGE`, or `ATTACHMENT_CHUNK` frame is received.
2. **Session Binding**: Every authenticated connection binds a unique tuple: `(AccountId, DeviceId, ConnectionId)`. Multiple devices under the same account maintain distinct connection states and distinct delivery cursors.
3. **Heartbeat Timers**: If no frame is received on an active connection for $1.5 \times \text{heartbeatInterval}$ (default 30 seconds), the reactor initiates graceful termination.

---

## 5. Typed Error Codes

Errors are transmitted in the `ERROR` frame (`0x0F`) with a 16-bit categorized error code, human-readable UTF-8 message, and optional contextual payload.

### 5.1 Protocol Errors (`0x1000` - `0x1FFF`)
- `0x1001`: `ERR_PROTOCOL_MALFORMED_HEADER`: Magic mismatch or malformed/truncated header.
- `0x1002`: `ERR_PROTOCOL_UNSUPPORTED_VERSION`: Version mismatch.
- `0x1003`: `ERR_PROTOCOL_FRAME_TOO_LARGE`: Frame size exceeds maximum threshold.
- `0x1004`: `ERR_PROTOCOL_INVALID_STATE`: Frame type disallowed in current connection state.
- `0x1005`: `ERR_PROTOCOL_DECODING_FAILURE`: Payload does not conform to message schema.
- `0x1006`: `ERR_PROTOCOL_CHECKSUM_MISMATCH`: Header CRC32C checksum mismatch.

### 5.2 Authorization Failures (`0x2000` - `0x2FFF`)
- `0x2001`: `ERR_AUTH_INVALID_CREDENTIALS`: Incorrect username or password.
- `0x2002`: `ERR_AUTH_TOKEN_EXPIRED`: Session token expired; refresh required.
- `0x2003`: `ERR_AUTH_TOKEN_INVALID`: Cryptographic signature check failed on token.
- `0x2004`: `ERR_AUTH_FORBIDDEN`: User lacks permission for target conversation or administrative action.
- `0x2005`: `ERR_AUTH_DEVICE_REVOKED`: Device has been logged out or revoked.

### 5.3 Overload & Backpressure (`0x3000` - `0x3FFF`)
- `0x3001`: `ERR_OVERLOAD_QUEUE_FULL`: Server mailbox / inbound task queue full.
- `0x3002`: `ERR_OVERLOAD_RATE_LIMIT_EXCEEDED`: Client exceeded token bucket send rate.
- `0x3003`: `ERR_OVERLOAD_SLOW_CONSUMER`: Client delivery queue overflowed; server disconnected client with resumable cursor.

### 5.4 Unavailable Durability (`0x4000` - `0x4FFF`)
- `0x4001`: `ERR_DURABILITY_QUORUM_LOST`: Raft consensus group lost majority.
- `0x4002`: `ERR_DURABILITY_LEADER_STEPDOWN`: Raft leader stepped down during consensus commit; client should retry.
- `0x4003`: `ERR_DURABILITY_DISK_FULL`: Local write-ahead log cannot allocate space for group fsync.
- `0x4004`: `ERR_DURABILITY_TIMEOUT`: Durability engine did not achieve quorum within configured deadline.

### 5.5 Business & Domain Rejections (`0x5000` - `0x5FFF`)
- `0x5001`: `ERR_DOMAIN_USER_NOT_FOUND`: Specified user does not exist.
- `0x5002`: `ERR_DOMAIN_USER_ALREADY_EXISTS`: Username already registered.
- `0x5003`: `ERR_DOMAIN_USER_BLOCKED`: Communication blocked by sender or recipient privacy settings.
- `0x5004`: `ERR_DOMAIN_CONVERSATION_NOT_FOUND`: Conversation ID unknown to state machine.
- `0x5005`: `ERR_DOMAIN_NOT_A_MEMBER`: User is not a participant in target conversation.
- `0x5006`: `ERR_DOMAIN_IDEMPOTENCY_CONFLICT`: `clientMessageId` reused with different content or parameters.
- `0x5007`: `ERR_DOMAIN_MESSAGE_NOT_FOUND`: Target message ID for edit/reaction/deletion does not exist.
- `0x5008`: `ERR_DOMAIN_INVALID_INPUT`: Invalid input or business constraint violation.

### 5.6 Generic and SDK-local failures
- `0xFFFF`: `UNKNOWN_ERROR`: Unknown internal error.

The Java `com.vibe.protocol.ErrorCode` enum is the canonical registry. The TypeScript SDK exports the same names and wire values and preserves the received unsigned value when decoding. Earlier SDK versions assigned several names to incompatible numeric values (including swapped overload and durability ranges). Consumers should use symbolic names from the corrected enum, not persisted old numeric meanings. An unrecognized wire value must not be treated as a successful command or inferred to be terminal. Local storage unavailability is emitted as `ClientErrorCode.OUTBOX_STORAGE_UNAVAILABLE` (`-1`), which cannot be received as an unsigned 16-bit server code; it does not imply a server durability failure.

---

## 6. Schema-Bound Payload Definitions

All string fields are encoded with a 2-byte unsigned length prefix followed by UTF-8 bytes (`[length: uint16][bytes: utf8]`). UUIDs are encoded as 16 raw bytes (`[mostSigBits: int64][leastSigBits: int64]`).

### 6.1 `HANDSHAKE` (`0x01`)
```
[clientVersion: uint32]
[clientIdLength: uint16][clientId: utf8]
[deviceIdLength: uint16][deviceId: utf8]
[capabilities: uint32]
```

### 6.2 `HANDSHAKE_ACK` (`0x02`)
```
[serverVersion: uint32]
[heartbeatIntervalMs: uint32]
[maxFrameSize: uint32]
[serverEpochTimestamp: int64]
[sessionSaltLength: uint16][sessionSalt: byte[]]
```

### 6.3 `AUTHENTICATE` (`0x03`)
```
[authMethod: uint8] (0x01: Password, 0x02: Token)
[usernameLength: uint16][username: utf8]
[credentialLength: uint16][credential: utf8 or binary token]
[deviceIdLength: uint16][deviceId: utf8]
```

### 6.4 `AUTH_RESULT` (`0x04`)
```
[status: uint8] (0x00: Success, 0x01: Failure)
[userIdLength: uint16][userId: utf8]
[tokenLength: uint16][token: utf8]
[tokenExpiresAt: int64]
[errorCode: uint16]
[errorMessageLength: uint16][errorMessage: utf8]
```

### 6.5 `COMMAND` (`0x06`)
```
[commandType: uint16]
[clientMessageIdLength: uint16][clientMessageId: utf8] (Idempotency key)
[conversationId: uuid (16 bytes)]
[bodyLength: uint32][body: binary payload specific to commandType]
```

### 6.6 `COMMAND_RESULT` (`0x07`)
```
[status: uint8] (0x00: Success, 0x01: Rejected)
[assignedSeq: int64] (Monotonic conversation sequence assigned by committed state machine)
[committedTimestamp: int64]
[errorCode: uint16]
[payloadLength: uint32][payload: binary]
```

For `SEND_MESSAGE`, a successful result is a positive assigned sequence, error code zero, and a payload containing the exact UTF-8 textual message UUID from the queued command (not an event UUID). The browser client checks these fields and the correlation ID before consuming the outbox record. A previously received event with a different authoritative sequence is a contradiction, not permission to clear the queue. A canonical status-1, sequence-`-1` business rejection is terminal; a timeout, overload, unknown or malformed result retains the immutable send bytes for later reconciliation. Delivered/read records are not downgraded by a command receipt. Browser local-storage persistence is best-effort and is not equivalent to Java's SQLite transaction. On reopening an authenticated browser account, the client rebuilds pending message rows from accepted, validated queued command envelopes before any transport attempt. Invalid or foreign-account records cannot contribute rows. Reopening does not synthesize server acceptance or advance the conversation cursor. The SDK emits a conversation-scoped local `outboxSettled` event after terminal receipt reconciliation, independently of network fanout. The event only refreshes the active account and conversation; pending/failed/committed/delivered states remain distinct. A timeout, malformed reply, or superseded generation is not a terminal settlement. This event reports the local cache/outbox state, not a new receipt or a guarantee of reload durability.

### 6.7 `SUBSCRIBE` (`0x08`)
```
[conversationId: uuid (16 bytes)]
[lastKnownSeq: int64] (Client requests events strictly > lastKnownSeq)
[limit: uint32]
[optional: parentCount: uint16][parentUUIDs: parentCount * 16 bytes]
```
The optional extension (0–100 UUIDs) opts into bounded reaction state for cached and newly replayed parents. The legacy 28-byte form is unchanged. Extended requests replay at most 100 messages.

### 6.8 `CONVERSATION_EVENT` (`0x09`)
```
[conversationId: uuid (16 bytes)]
[seqNumber: int64] (Durable mutation sequence, or snapshot watermark for type 0x0A)
[eventId: uuid (16 bytes)]
[eventType: uint16] (0x01: MessageSent, 0x02: MessageEdited, 0x03: MessageDeleted, 0x04: ReactionAdded, 0x05: ReactionRemoved, 0x06: MemberJoined, 0x07: MemberLeft, 0x08: Typing, 0x09: Presence, 0x0A: ReactionSnapshot)
[senderUserIdLength: uint16][senderUserId: utf8]
[timestamp: int64]
[payloadLength: uint32][payload: event-specific binary]
```

ReactionSnapshot is an opt-in reconciliation event, not a new mutation. Its sender is empty and its body is `[messageId: uuid][status: uint8][actorCount: uint16][emoji: string][actor: string]...`; status 0 is complete, status 1 is unavailable with zero actors. Never acknowledge a snapshot watermark as delivered. See [reconnect reaction snapshots](reconnect-reaction-snapshots.md) for merge rules and limits.

### 6.9 `ACKNOWLEDGE` (`0x0A`)
```
[conversationId: uuid (16 bytes)]
[ackType: uint8] (0x01: DELIVERED, 0x02: READ)
[upToSeq: int64] (Cumulative sequence cursor acknowledged)
[ackTimestamp: int64]
```

### 6.10 `ATTACHMENT_CHUNK` (`0x0D`)
```
[attachmentId: uuid (16 bytes)]
[chunkIndex: uint32]
[totalChunks: uint32]
[checksumCRC32C: uint32]
[chunkDataLength: uint32][chunkData: byte[]]
```

---

## 7. Socket Framing & Incremental Decoding Invariants

1. **Incremental Buffering**: The decoder maintains an internal accumulator buffer per connection. If a socket read delivers fewer than 24 bytes, the selector reactor leaves the partial data in the buffer and waits for subsequent `OP_READ` notifications.
2. **Buffer Compaction**: When frames are sliced from a direct `ByteBuffer`, the remaining unread bytes are compacted using `ByteBuffer.compact()` or held in a ring buffer to avoid memory copies.
3. **Frame Packing**: Multiple consecutive frames arriving in a single TCP packet or TLS record are processed in a single reactor pass without yielding the thread prematurely.
4. **Slow Producer / Stalled Peer**: Channels with partial frames that remain uncompleted for longer than the connection idle timeout are safely reaped.


Browser storage retention: the client retains identities from its last successful local-storage image. If a known persisted command cannot be removed after a matching receipt, the in-memory queue is restored, the optimistic row is left unresolved, and dispatch pauses until the same immutable command can reconcile again. Memory-only commands may still settle locally, with an explicit durability-unavailable warning. This is not a cross-tab atomic transaction, and a failed storage operation does not imply that the remote command failed.

### Native outbox reconnect wake

The Java client's queued command bytes are durable local records. A token-resumed connection publishes an authenticated-session wake to the single outbox worker. That wake is level-triggered: if the previous worker is still unwinding after an unresolved result, the newest authenticated local session stays requested until the worker releases ownership. A request published during release either acquires ownership itself or is observed by the releasing worker; it cannot be dropped merely because the old and new connections share the same immutable local session. Requests coalesce rather than creating one queued task per event. Authentication and account ownership are checked again when sending each command. A failed/uncertain command does not schedule its own retry without a new authenticated wake.

The integration test holds the drain at its release boundary after a real server commit and injected ambiguous reply on a local TCP proxy, reconnects using the same token and SQLite account store, then releases the worker. The exact command identity and payload replay, the returned sequence equals the original committed result, and the server contains only one message. This tests the local wake race under controlled scheduling, not a guarantee of network-delivery timing or a universal exactly-once promise.


### Selected reaction-snapshot capability

A client may request capability `0x100` in HANDSHAKE. For a supported request, HANDSHAKE_ACK appends a 32-bit granted-capability mask after its length-delimited salt, leaving the legacy response unchanged for clients that did not request the feature. Without the grant, a client must not send the snapshot-only extension. In SUBSCRIBE, the high bit `0x8000` on the optional parent count selects snapshot-only mode; the low bits must be 1–100 and both replay fields must be zero. The server only returns the requested visible parent states for an authenticated conversation member, without replaying messages or moving the delivery cursor. Existing 28-byte and ordinary parent-list forms remain unchanged.

Selected snapshot receipt capability `0x200` supplements `0x100`. Clients requiring precise selected-refresh completion request both bits and enable the control only when both are granted. Selected response envelopes echo the SUBSCRIBE correlation ID; normal replay snapshots retain ID zero. A request with no visible parent receives a correlated `DOMAIN_MESSAGE_NOT_FOUND` without disclosing whether a parent exists in another conversation. A complete, unavailable, malformed or stale result is distinguished by the client; none is a delivery ACK.

The receipt-aware SDK uses negative signed correlation IDs for the dedicated request namespace; the server echoes the signed ID unchanged. This prevents expired errors from entering unrelated session handling without keeping infinite tombstones.

### Live message mutations

MESSAGE_EDITED contains the target UUID and exact length-prefixed replacement text. MESSAGE_DELETED contains only the target UUID. The server requires current membership, author-only editing and author/owner deletion; a deleted message cannot emit another fresh mutation or accept fresh replies/reactions. Original durable receipts retain existing idempotent replay semantics. The live browser SDK applies mutations to known committed parents by monotonic mutation sequence, preserves the immutable send sequence, validates edit author and trusts authenticated server deletion authority. Duplicate/older events cannot restore content; deleted messages clear attachment and actor display state, and unknown, malformed or conflicting events do not advance delivery acknowledgments. Existing reply quotes reflect the edited content or tombstone. Live events remain separate from selected reconciliation below.


### Selected message content reconciliation

Capability 0x400 grants an authenticated selected-content query. Request
body (0x10) consists of exactly 32 bytes: conversation UUID, then known
message UUID. The server checks current membership, history visibility,
blocking policy and a committed mutation for that parent. Missing or
unavailable state returns a correlated DOMAIN_MESSAGE_NOT_FOUND, with
no distinction revealing whether a foreign message exists.

The response (0x11) is at most 65536 bytes and uses network byte order:

```
conversation UUID | message UUID
sendSeq i64 | mutationSeq i64 | watermark i64 | editedAt i64
sender user ID short UTF-8 | mutation actor user ID short UTF-8
reply-present u8 | [reply UUID] | deleted u8 | content short UTF-8
```

Each short string has an unsigned 16-bit byte length. Flags must be 0
or 1, identities nonblank, sendSeq positive, mutationSeq greater than
sendSeq and no larger than the watermark. A tombstone has empty text.
Truncation, invalid UTF-8 or trailing bytes are rejected.

The TypeScript SDK requests 0x400 during handshake and only enables
refresh after the grant and authentication. It uses bounded negative
correlation IDs and requires the response to match the known parent,
immutable send sequence, original sender and reply link in the active
account store. A newer mutation goes through the same monotonic
storage reducer as a live event; an exact already-known mutation is
idempotent. An older or conflicting response, timeout, old connection
or auth scope cannot alter a new account. Selected responses do not
send ACKs or advance delivery cursors. Reconnection requests up to 32
known, nondeleted, committed parents across cached conversations;
older known parents can be selected explicitly. This is bounded
reconciliation for in-memory known content, not full historical replay
or durable persistence of every message across client reload.


### Membership role authority and durable replay compatibility

A new ADD_MEMBER command may be issued only by an owner or administrator.
Both the requested role and the target's existing role (if any) must be
strictly subordinate to the caller. An owner may invite, promote or demote
members and administrators; an administrator may manage ordinary members.
Neither may create another owner using this operation or modify their own
or an equal/higher role. Ownership transfer is not an ADD_MEMBER operation.
A denial consumes no conversation sequence and emits no membership event.
Authorized role updates keep the original join sequence and receipt state.

The public ADD_MEMBER command body is unchanged. Durable new ADD_MEMBER
entries append the server-selected four-byte ROL2 marker, committing the
strict policy along with the command. Only authoritative WAL/Raft apply
recognizes the unmarked historical format with its legacy policy. New
submissions are always normalized to the strict policy; public decoding does
not accept a policy suffix. The business identity fingerprint remains the
original command body, so exact prior receipts may be returned without a
fresh mutation. Unknown durable markers are rejected. Already committed
history is not retroactively reinterpreted; this change does not revoke
existing roles created by older policy or resolve ownership transfer.

All replicas must upgrade together before writing the new durable format;
a mixed-version deployment or rollback to an older permissive binary is
not supported. This reflects a policy change, not a new public wire version.
Native tests cover real legacy WAL reconstruction, a strict denied command
and a permitted member command through restart, exact legacy receipt replay,
replicated state-machine log application of both formats, and authenticated
command handling. A message already committed under old policy is not deleted.
