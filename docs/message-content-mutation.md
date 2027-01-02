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
