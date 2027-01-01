# Reaction mutation authority and live delivery

Every add/remove is authorized against the target conversation. Being a member of one conversation is not authority to modify a message from another. Validate membership and the message's actual conversation before incrementing the sequence or mutating reaction state. An invalid command leaves both conversation sequences and message reactions unchanged.

A successful removal has a conversation sequence and emits a typed REACTION_REMOVED event with the same inner layout as REACTION_ADDED (message UUID, length-prefixed emoji). Its event identity derives from conversation and assigned sequence. The existing serialized delivery lane fans this event out to connected members. A retry of the same idempotency key returns the original receipt without dispatching a second event.

The tests exercise foreign add/remove, nonmember removal, sequence preservation, removal payload, idempotent replay, and actual delivery-engine monotonic fanout to a second member. This is the domain and live-delivery boundary. Reconnection currently replays message snapshots rather than a complete reaction event history, and the browser reaction controls are still local-only. They require separate SDK/replay and UI integration; do not treat this change as a complete synchronized reaction product.
