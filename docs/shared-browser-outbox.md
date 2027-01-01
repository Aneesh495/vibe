# Coordinating a browser outbox across contexts

The existing browser image is a bounded JSON queue in an authenticated
server/account namespace. Saving a stale copy of that image overwrites
another tab's changes even when each tab has a correct individual FIFO.

The SDK's asynchronous shared operations serialize read/modify/write under
an origin-scoped Web Lock named for the namespace. Inside that lock they
reload the latest validated image, preserve records known only in memory
after storage failures, and never reintroduce previously persisted records
that a different context removed. Every dispatch first obtains a fresh
head and records its attempt. A separate namespace drain lock spans the
real network request and settlement, so cooperating contexts do not
simultaneously dispatch the same head. The mutation lock remains separate
so offline appends do not wait for the network.

A browser without Web Locks uses memory-only outbox storage and reports
unavailable reload durability; it does not overwrite the shared legacy
image. Node-only tests use a realm-local serial lock; this is not a
cross-process claim. Legacy synchronous storage primitives are single
context helpers. Real SDK login, enqueue, attempt and settlement use
the asynchronous shared protocol. Auth generations still fence stale
network outcomes. Server-side exact command identity/idempotency remains
necessary across crashes or unsupported clients.

The three native SDK controls exercise simultaneous independent same-account
writers, a stale context after another settles, and overlapping drains
using actual SDK calls and synthetic wire receipts. Browser locks are
the coordination mechanism; the Node controls validate the protocol
with its realm fallback. Old application versions that do not use the
protocol are not cross-context-safe.

The Chromium fixture separately shares an origin between two real tabs,
verifies both writes and settlement, observes the pending browser drain
lock, and checks the memory-only unsupported-lock fallback. This is
cooperative same-origin coordination, not arbitrary external writers.
