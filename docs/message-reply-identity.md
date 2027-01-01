# Message reply identity and idempotent replay

The binary send command can optionally refer to a parent message UUID.
The authoritative state machine must validate that the parent exists in
the intended conversation before a new sequence is assigned. Unknown
and foreign references share one error result. A fresh command also may
not replace an already registered message UUID in the global index;
existing messages and their stable references must remain immutable.

For an apparent idempotent send replay, the historical integer content
hash is still checked. Older records do not include the reply target or
generated message UUID in that hash. Consequently the replay also checks
the committed message identity, original result UUID, sequence, sender,
conversation, client ID, and reply target, against the actual stored
message. This preserves valid persisted retry records without changing
their hash or deriving the identity from edited message text. An exact
retry returns the saved sequence and original UUID without another
mutation, even if a caller regenerates its proposed UUID (the existing
server deduplication contract); changed reply metadata is a conflict. This is not a general collision-proof command
digest redesign or a migration of previously invalid historical logs.

Native controls exercise valid replies, missing and foreign parents,
no allocated sequence on rejection, a changed reply target under an
existing client key, a fresh key attempting to overwrite an existing
message UUID, and exact retry after snapshot restoration. The existing
Java command/event codecs and durability delivery tests remain in use.
The browser composer does not yet send reply metadata; its wire support
is a separate client change.
