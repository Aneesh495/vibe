# Reconnect reaction state
The TypeScript subscriber can append a 16-bit count followed by up to 100 cached parent UUIDs to the original 28-byte subscription. Missing extension means the legacy replay behavior. An empty extension opts into state for newly replayed messages. On an extended request the server replays at most 100 messages, then captures state for their IDs plus the requested parents. Unknown and foreign parents are omitted.

Each 0x000A conversation event carries a parent UUID, one-byte completeness status (0 complete, 1 unavailable), a 16-bit count and pairs of length-prefixed UTF-8 emoji/actor keys. The envelope sequence is a **snapshot watermark**, not a message delivery cursor. The state machine captures that watermark and reaction sets under the mutation monitor; the server does not advance its delivery cursor for the snapshot and the browser never acknowledges it as a durable event.

A complete set replaces older observed state, including missed removals, but preserves per-actor live events with sequence greater than the watermark (including tombstones). Older snapshots cannot overwrite newer snapshots. Malformed or unknown-parent snapshots never replace state. Explicit unavailable status preserves last-known actors and independently advances the unavailable watermark; only an equal or newer complete snapshot clears that state. Reaction changes are disabled while state is unavailable. The SDK emits only actual state differences to its existing reaction listener.

A snapshot is bounded to 256 actor entries and 64 KiB; oversize parents yield an explicit unavailable state rather than a falsely complete truncated set. Cached parents beyond the most recent 100 are not proactively refreshed by reconnect. Legacy clients still use existing message/event behavior. This is targeted state reconciliation, not general durable history replay, and does not add offline reaction commands or edit/delete recovery.



A selected older committed message can request an authoritative reaction state independently of reconnect replay. The client gates the new wire mode on the current socket's granted capability, validates a cached parent and sends one explicit snapshot-only request. The browser refresh button does not clear stale state or change local actors until a complete current snapshot arrives; old server and offline cases leave it disabled. No history replay, delivery acknowledgement or offline reaction queue is introduced.

### Correlated selected refresh receipts

Capability 0x200 adds a correlated receipt to selected snapshot requests, alongside 0x100. The SDK requires both grants, tracks at most 32 pending requests with one per parent, and checks account generation, parent, conversation, snapshot shape and watermark before reporting completion. Equal already-observed watermarks can confirm availability without replacing actors; stale or mismatched receipts cannot change state. Unavailable preserves last-known actors, late or timed-out replies are ignored, and disconnect/account switch rejects pending receipts. Older server grants cannot silently enable this receipt UI. Unsolicited reconnect snapshots still use correlation zero, and no snapshot moves the delivery cursor.

The current SDK allocates negative signed wire correlation IDs exclusively for selected receipt requests. A response in that namespace after expiry cannot emit unrelated session errors or mutate state; no growing tombstone list is needed. The server echoes the exact signed ID, and other clients remain free to use positive IDs.
