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
policy is recoverable from those bytes. This is the search authority
boundary and a prerequisite for selected content reconciliation, not a
claim that all old delivery paths implement FROM_JOIN.
