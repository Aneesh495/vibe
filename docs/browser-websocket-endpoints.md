# Browser WebSocket endpoint contract

Local development can use a host and port (default 8080), producing ws://host:port/ws. A full ws:// or wss:// URI is also accepted; an origin-only URI uses /ws and an explicit path is preserved. IPv6 hosts are bracketed when building an endpoint. Invalid ports, username/password userinfo, query strings, fragments and non-WebSocket schemes are refused before a VibeClient is created.

An HTTPS-hosted frontend requires WSS. It starts with an empty bridge destination and the standard secure port instead of implying that the static hosting origin runs Vibe's backend. Merchants or operators must supply a real TLS-enabled bridge with a browser-trusted certificate; no production backend is provisioned by this change. Authentication still waits for a correlated protocol handshake. The HTTP local bridge workflow and existing account-scoped offline outbox are unchanged.

Chromium tests use a local TLS fixture and the actual login UI, verify the resolved endpoint, reject invalid values before connect, and retain explicit local and secure custom paths. The fixture mocks the backend handshake; passing tests do not assert that an external WebSocket service is available.
