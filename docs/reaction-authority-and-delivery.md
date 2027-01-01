# Reaction mutation authority and live delivery

Every add/remove is authorized against the target conversation. Being a member of one conversation is not authority to modify a message from another. Validate membership and the message's actual conversation before incrementing the sequence or mutating reaction state. An invalid command leaves both conversation sequences and message reactions unchanged.

A successful removal has a conversation sequence and emits a typed REACTION_REMOVED event with the same inner layout as REACTION_ADDED (message UUID, length-prefixed emoji). Its event identity derives from conversation and assigned sequence. The existing serialized delivery lane fans this event out to connected members. A retry of the same idempotency key returns the original receipt without dispatching a second event.

The tests exercise foreign add/remove, nonmember removal, sequence preservation, removal payload, idempotent replay, and actual delivery-engine monotonic fanout to a second member. This is the domain and live-delivery boundary. Reconnection currently replays message snapshots rather than a complete reaction event history, and the browser reaction controls are still local-only. They require separate SDK/replay and UI integration; do not treat this change as a complete synchronized reaction product.


## TypeScript live transport

Both reaction commands serialize the target message UUID before the
conversation UUID, as in the Java codecs. The authenticated client
requires a known committed parent and an open live session; the outer
and inner command identifiers and conversation match. A matching
positive sequence and exact `OK` command result confirms an explicit
add/remove, not an optimistic toggle. A timeout, reject, invalid result,
or account switch cannot mutate the local row on its own. Reactions
are not part of the durable offline message outbox.

The event decoder requires an exact bounded UUID + UTF-8 emoji body.
The account-scoped in-memory version map is keyed by conversation,
message, emoji and actor. Removals retain tombstones so an older add
cannot resurrect the reaction. Repeated message delivery preserves
known live reactions, and duplicate or older valid live updates cannot
reverse a newer one. Unknown parents and malformed or conflicting
equal-sequence events are not acknowledged. This is live convergence
for known parents, not recovery of missed reactions across reconnects:
the existing replay endpoint sends message snapshots and does not yet
carry reaction history.

The TypeScript tests independently decode the Java wire layout, test
add/remove results, reordered/duplicate events, malformed bodies,
foreign conversations, account changes, and arbitrary reaction keys.
