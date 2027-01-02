# Committed message content versions

A message's send sequence identifies its immutable position in the conversation. An
edit or deletion is a new committed conversation event, with a strictly later
sequence assigned by the domain state machine. The edit timestamp is useful for
display, but a client clock can move backward and cannot order changes reliably.

The stored message now records the most recent committed content mutation's
sequence and actor ID alongside the original send sequence. A reaction does
not advance this content version. An owner's deletion is attributed to the
owner, not necessarily the sender. Retrying the original command preserves its
receipt and does not create a new mutation. A deleted message remains terminal.

Snapshot restoration preserves these fields. Older snapshots without them
restore with sequence zero and null actor, which indicate unavailable mutation
metadata; neither the timestamp nor the original sender can reconstruct the
order or actor. No new client reconciliation protocol is implied by this
storage contract.

The domain regression covers a send, edit and owner deletion with decreasing
timestamps, intervening reaction, exact retries before and after restoration,
and a legacy snapshot stripped of the new fields.

## Historical visibility fence

The original send sequence is also the history visibility coordinate, not
the most recent edit sequence. On a successful new membership command, store
the committed join sequence; an active member's role update retains its
join boundary and cursors. Rejoining after removal establishes a new
boundary. FROM_JOIN search admits an existing member only for a send
sequence at or after the known join. An edited message cannot acquire a
new history position by virtue of its edit.

Conversation snapshots persist the policy and member join sequence. A
legacy snapshot with a missing member join sequence does not fabricate a
join time; it cannot authorize FROM_JOIN history. Legacy snapshots missing
the policy retain the original default ALL behavior because no historical
policy is recoverable from those bytes. The same boundary applies to search, cursor-based send-message replay,
and selected reaction/content queries. Message-bearing live fanout uses the original parent boundary as well,
including edits, deletions and reaction mutations. This does not revoke
bytes already queued, nor make send replay a complete mutation-event replay.

## Selected content query

A negotiated capability (0x400) enables CONTENT_SNAPSHOT_REQUEST (0x10)
with exactly two UUIDs: conversation and known message. The server uses
the authenticated session and current history policy, refuses blocked,
foreign, unversioned or oversize parents, and returns a correlated
CONTENT_SNAPSHOT_RESULT (0x11) with original send identity, latest
mutation sequence and actor, conversation high-water mark, reply parent,
timestamp, explicit deletion flag and content. Tombstones carry empty
content; absent snapshots return a generic unavailable error. The
response is bounded to 64 KiB and strings use strict UTF-8. Neither
snapshot metadata nor the correlation ID advances delivery/ACK state.
A request is one parent; callers may issue bounded batches separately.

Native tests cover restored history authorization, immutable previously
captured snapshots and real loopback selection after an old message has
been edited/deleted, including malformed and unnegotiated requests. This
covers the server-side protocol. The TypeScript/browser SDK also negotiates
the capability and applies a bounded reconnect refresh for known committed
parents. Fresh replay without prior parent state and Java SDK parity remain
separate concerns.


### Selective desktop refresh

The Java desktop chat exposes **Refresh message from server** on a selected
committed message with verified reply identity. It issues at most one
in-flight request for the selected conversation and local session; scrolling,
rendering, ordinary message events and list refreshes do not issue snapshot
requests. A positive response updates the current message projection without
advancing the delivery cursor. Unavailable content is reported as
"No authoritative update available", not as a deletion or proof of freshness.
A session or conversation change invalidates the UI completion, preventing an
older selection from repopulating or relabeling the current chat. This is
explicit recovery for known messages, not automatic reconciliation of an
entire history, unseen messages, or every reconnect.
