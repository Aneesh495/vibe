// The browser frontend may be hosted separately from the WebSocket bridge.
// Resolve and validate the destination before creating a client or sending credentials.
export function socketEndpoint(hostOrUrl: string, port: string, pageProtocol: string): string {
  const input = hostOrUrl.trim();
  const secure = pageProtocol === 'https:';
  if (!input || /[\s\\?#]/.test(input)) {
    throw new Error('Enter a bridge host or WebSocket URL without whitespace, query or fragment.');
  }
  let url: URL;
  try {
    if (input.includes('://')) {
      url = new URL(input);
      if (url.protocol !== 'ws:' && url.protocol !== 'wss:') {
        throw new Error('Use a ws:// or wss:// endpoint.');
      }
      if (url.username || url.password || /^wss?:\/\/[^/]*@/i.test(input)) {
        throw new Error('WebSocket URLs must not contain credentials.');
      }
      // An origin-only value uses Vibe's documented bridge route. Preserve
      // an explicitly supplied path, including a deliberately supplied root.
      if (/^wss?:\/\/[^/]+$/i.test(input)) url.pathname = '/ws';
    } else {
      if (input.includes('/') || input.includes('@')) {
        throw new Error('Use a host and port, or enter a complete WebSocket URL.');
      }
      if (!/^\d{1,5}$/.test(port.trim()) || Number(port) < 1 || Number(port) > 65535) {
        throw new Error('Bridge port must be between 1 and 65535.');
      }
      let host = input;
      if (host.includes(':') && !host.startsWith('[')) {
        if (host.split(':').length < 3) throw new Error('Enter the port separately.');
        host = '[' + host + ']';
      }
      url = new URL(`${secure ? 'wss' : 'ws'}://${host}:${Number(port)}/ws`);
    }
  } catch (error) {
    if (error instanceof TypeError) throw new Error('Invalid WebSocket host or endpoint.');
    throw error;
  }
  if (!url.hostname || url.port === '0' || url.username || url.password || url.search || url.hash) {
    throw new Error('Invalid WebSocket endpoint.');
  }
  if (secure && url.protocol !== 'wss:') {
    throw new Error('HTTPS pages require a secure wss:// endpoint.');
  }
  return url.href;
}
