import assert from 'node:assert/strict';
import test from 'node:test';
import { Frame, FrameEncoder } from '../src/protocol/frame.js';
import { FrameType } from '../src/protocol/types.js';
import { VibeWebSocketTransport } from '../src/transport/websocket.js';

class FakeSocket {
  static CONNECTING = 0;
  static OPEN = 1;
  static CLOSING = 2;
  static CLOSED = 3;
  static instances: FakeSocket[] = [];
  readyState = FakeSocket.CONNECTING;
  binaryType = '';
  onopen: (() => void) | null = null;
  onmessage: ((event: { data: ArrayBuffer }) => void) | null = null;
  onclose: (() => void) | null = null;
  onerror: ((error: unknown) => void) | null = null;
  constructor(public url: string) { FakeSocket.instances.push(this); }
  open() { this.readyState = FakeSocket.OPEN; this.onopen?.(); }
  close() { this.readyState = FakeSocket.CLOSING; }
  closed() { this.readyState = FakeSocket.CLOSED; this.onclose?.(); }
  message(data: Uint8Array) { this.onmessage?.({ data: Uint8Array.from(data).buffer }); }
  send(_data: ArrayBuffer) {}
}

function fixture() {
  const original = globalThis.WebSocket;
  FakeSocket.instances = [];
  Object.defineProperty(globalThis, 'WebSocket', { value: FakeSocket, configurable: true });
  const states: string[] = [];
  const received: bigint[] = [];
  const transport = new VibeWebSocketTransport('ws://localhost:9000/ws',
    f => received.push(f.header.correlationId), s => states.push(s));
  const bytes = (id: bigint) => FrameEncoder.encode(Frame.create(FrameType.HEARTBEAT, id, new Uint8Array([1, 2, 3])));
  return { transport, states, received, bytes, restore() {
    transport.close();
    Object.defineProperty(globalThis, 'WebSocket', { value: original, configurable: true });
  } };
}

test('stale socket callbacks cannot change new connection or deliver its frames', () => {
  const f = fixture();
  try {
    f.transport.connect();
    const first = FakeSocket.instances[0];
    first.open();
    f.transport.close();
    f.transport.connect();
    const second = FakeSocket.instances[1];
    second.open();
    const before = [...f.states];
    first.open();
    first.message(f.bytes(99n));
    first.closed();
    assert.deepEqual(f.states, before);
    assert.deepEqual(f.received, []);
    assert.equal(f.transport.metrics.rxFrames, 0);
    assert.equal(f.transport.isOpen(), true);
    second.message(f.bytes(2n));
    assert.deepEqual(f.received, [2n]);
  } finally { f.restore(); }
});

test('decoder fragments belong to one socket; reconnect starts with an empty decoder', () => {
  const f = fixture();
  try {
    f.transport.connect();
    const first = FakeSocket.instances[0];
    first.open();
    const old = f.bytes(11n);
    first.message(old.slice(0, 9));
    f.transport.close();
    f.transport.connect();
    const second = FakeSocket.instances[1];
    second.open();
    const fresh = f.bytes(22n);
    second.message(fresh.slice(0, 8));
    first.closed();
    first.message(old.slice(9));
    second.message(fresh.slice(8));
    assert.deepEqual(f.received, [22n]);
    assert.equal(f.transport.metrics.rxFrames, 1);
  } finally { f.restore(); }
});

test('closing while CONNECTING notification is dispatched cannot create a live socket', () => {
  const original = globalThis.WebSocket;
  FakeSocket.instances = [];
  Object.defineProperty(globalThis, 'WebSocket', { value: FakeSocket, configurable: true });
  let transport!: VibeWebSocketTransport;
  transport = new VibeWebSocketTransport('ws://localhost:9000/ws', () => {},
    state => { if (state === 'CONNECTING') transport.close(); });
  try {
    transport.connect();
    assert.equal(FakeSocket.instances.length, 0);
    assert.equal(transport.isOpen(), false);
  } finally {
    transport.close();
    Object.defineProperty(globalThis, 'WebSocket', { value: original, configurable: true });
  }
});
