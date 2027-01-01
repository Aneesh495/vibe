import assert from 'node:assert/strict';
import test from 'node:test';
import { VibeClient } from '../src/client/client.js';
import { VibeClientStorage, decodeQueuedSend, type OutboxItem } from '../src/storage/storage.js';
import { Frame } from '../src/protocol/frame.js';
import { BufferUtil, encodeCommand } from '../src/protocol/payloads.js';
import { encodeSendMessageCommand } from '../src/protocol/commands.js';
import { CommandType, EventType, FrameType, MessageDeliveryStatus } from '../src/protocol/types.js';

const conversation = '00000000-0000-4000-8000-000000000002';
const tick = () => new Promise<void>(resolve => setImmediate(resolve));
class MemoryStorage {
  entries = new Map<string, string>();
  fail = false;
  getItem(key: string) { return this.entries.get(key) ?? null; }
  setItem(key: string, value: string) {
    if (this.fail) throw new Error('synthetic quota');
    this.entries.set(key, value);
  }
  removeItem(key: string) { this.entries.delete(key); }
}
function installStorage() {
  const storage = new MemoryStorage();
  Object.defineProperty(globalThis, 'localStorage', { value: storage, configurable: true });
  return storage;
}
function item(user = 'alice', id = 'client-fixed'): OutboxItem {
  const body = encodeSendMessageCommand({
    commandId: 'ffffffff-ffff-4fff-8fff-ffffffffffff', timestamp: 9n,
    callerUserId: user, callerDeviceId: 'dev', clientMessageId: id,
    messageId: '00000000-0000-4000-8000-000000000003',
    conversationId: conversation, content: 'synthetic\0é',
  });
  return {
    clientMessageId: id, commandType: CommandType.SEND_MESSAGE,
    conversationId: conversation, payload: encodeCommand({
      commandType: CommandType.SEND_MESSAGE, clientMessageId: id, conversationId: conversation, body,
    }), createdAt: 123, retryCount: 0,
  };
}
function auth(user: string, cid: bigint) {
  const token = 'synthetic-session-secret';
  const buf = new ArrayBuffer(1 + BufferUtil.stringByteLength(user) + BufferUtil.stringByteLength(token) + 8 + 2 + 2);
  const v = new DataView(buf);
  let at = BufferUtil.writeString(v, 1, user);
  at = BufferUtil.writeString(v, at, token);
  v.setBigInt64(at, 123n, false);
  BufferUtil.writeString(v, at + 10, '');
  return Frame.create(FrameType.AUTH_RESULT, cid, new Uint8Array(buf));
}
function result(cid: bigint, status = 0) {
  const bytes = new Uint8Array(23);
  bytes[0] = status;
  return Frame.create(FrameType.COMMAND_RESULT, cid, bytes);
}
function harness(user: string, wsUrl = 'ws://localhost:9000/ws') {
  const sdk = new VibeClient({ wsUrl, deviceId: 'synthetic-device' });
  const transport = { open: true, isOpen() { return this.open; }, send() { return true; } };
  const commands: Frame[] = [];
  let reply: (frame: Frame) => Promise<Frame> = async f => result(f.header.correlationId);
  Object.assign(sdk, {
    transport,
    async send(frame: Frame) {
      if (frame.header.type === FrameType.AUTHENTICATE) return auth(user, frame.header.correlationId);
      commands.push(frame);
      return reply(frame);
    },
  });
  return { sdk, transport, commands, setUser: (u: string) => { user = u; },
    setReply: (fn: (frame: Frame) => Promise<Frame>) => { reply = fn; } };
}

test('explicit outbox namespace round trips exact bytes, retains original duplicate and persists removal', () => {
  installStorage();
  const a = new VibeClientStorage('test-a:');
  const original = item();
  a.enqueueOutbox(original);
  const conflicting = item('alice', original.clientMessageId);
  conflicting.payload[0] ^= 1;
  a.enqueueOutbox(conflicting);
  const restored = new VibeClientStorage('test-a:');
  assert.deepEqual(restored.getPendingOutbox(), [original]);
  assert.deepEqual(new VibeClientStorage('test-b:').getPendingOutbox(), []);
  restored.removeOutbox(original.clientMessageId);
  assert.deepEqual(new VibeClientStorage('test-a:').getPendingOutbox(), []);
});

test('quota failures keep pending bytes in memory and report unavailable reload durability', () => {
  const local = installStorage();
  const storage = new VibeClientStorage('quota:');
  local.fail = true;
  assert.equal(storage.enqueueOutbox(item()), false);
  assert.deepEqual(storage.getPendingOutbox(), [item()]);
  assert.deepEqual(new VibeClientStorage('quota:').getPendingOutbox(), []);
});

test('authenticated scope isolates account/server, negative acknowledgements retain exact queued command', async () => {
  const local = installStorage();
  const first = harness('alice');
  await first.sdk.login('alice', 'synthetic');
  first.transport.open = false;
  await first.sdk.sendMessage(conversation, 'queued message');
  const pending = first.sdk.storage.getPendingOutbox()[0];
  assert.ok(pending);

  const other = harness('bob');
  await other.sdk.login('bob', 'synthetic');
  await tick();
  assert.equal(other.commands.length, 0);
  const differentServer = harness('alice', 'ws://localhost:9001/ws');
  await differentServer.sdk.login('alice', 'synthetic');
  await tick();
  assert.equal(differentServer.commands.length, 0);

  const rejected = harness('alice');
  rejected.setReply(async frame => result(frame.header.correlationId, 1));
  await rejected.sdk.login('alice', 'synthetic');
  await tick();
  assert.equal(rejected.commands.length, 1);
  assert.deepEqual(rejected.commands[0].payload, pending.payload);
  assert.equal(rejected.sdk.storage.getPendingOutbox().length, 1);

  const ok = harness('alice');
  await ok.sdk.login('alice', 'synthetic');
  await tick();
  assert.equal(ok.commands.length, 1);
  assert.deepEqual(ok.commands[0].payload, pending.payload);
  assert.deepEqual(ok.sdk.storage.getPendingOutbox(), []);
  const reloaded = harness('alice');
  await reloaded.sdk.login('alice', 'synthetic');
  await tick();
  assert.equal(reloaded.commands.length, 0);
  assert.ok(!JSON.stringify([...local.entries]).includes('synthetic-session-secret'));
});

test('late result from an old account cannot clear a different account queue', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  h.transport.open = false;
  await h.sdk.sendMessage(conversation, 'alice only');
  const aliceId = h.sdk.storage.getPendingOutbox()[0].clientMessageId;
  h.transport.open = true;
  let finish!: (frame: Frame) => void;
  h.setReply(frame => new Promise(resolve => { finish = resolve; }));
  await h.sdk.login('alice', 'synthetic');
  await tick();
  const old = h.commands[0];
  h.setUser('bob');
  await h.sdk.login('bob', 'synthetic');
  h.transport.open = false;
  await h.sdk.sendMessage(conversation, 'bob only');
  const bob = h.sdk.storage.getPendingOutbox();
  assert.equal(bob.length, 1);
  assert.notEqual(bob[0].clientMessageId, aliceId);
  finish(result(old.header.correlationId));
  await tick();
  assert.deepEqual(h.sdk.storage.getPendingOutbox(), bob);
});

test('damaged conversation cache and malformed/foreign records do not discard the valid queued cohort', () => {
  const local = installStorage();
  const record = item('alice');
  local.setItem('safe:conversations', '{bad');
  local.setItem('safe:outbox-v1', JSON.stringify([
    { ...record, payload: Array.from(record.payload) },
    { ...item('bob', 'other-account'), payload: Array.from(item('bob', 'other-account').payload) },
    { ...item('alice', 'bad-bytes'), payload: [256, -1, 'bad'] },
  ]));
  const storage = new VibeClientStorage('safe:', 'alice');
  assert.deepEqual(storage.getPendingOutbox(), [record]);
  assert.equal(storage.outboxDurable, false);
});

function deliveredEvent(messageId: string, clientId: string, content: string, seq = 42n): Frame {
  const body = new ArrayBuffer(16 + BufferUtil.stringByteLength(clientId) +
    BufferUtil.stringByteLength(content) + 2);
  const view = new DataView(body);
  let offset = BufferUtil.writeUUID(view, 0, messageId);
  offset = BufferUtil.writeString(view, offset, clientId);
  BufferUtil.writeString(view, offset, content);
  const payload = new Uint8Array(body);
  const bytes = new ArrayBuffer(16 + 8 + 16 + 2 + BufferUtil.stringByteLength('alice') +
    8 + BufferUtil.bytesLength(payload));
  const outer = new DataView(bytes);
  offset = BufferUtil.writeUUID(outer, 0, conversation);
  outer.setBigInt64(offset, seq, false);
  offset += 8;
  offset = BufferUtil.writeUUID(outer, offset, 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee');
  outer.setUint16(offset, EventType.MESSAGE_SENT, false);
  offset += 2;
  offset = BufferUtil.writeString(outer, offset, 'alice');
  outer.setBigInt64(offset, 1234n, false);
  BufferUtil.writeBytes(outer, offset + 8, payload);
  return Frame.create(FrameType.CONVERSATION_EVENT, 0n, new Uint8Array(bytes));
}

test('message delivery uses inner message identity and an earlier delivery survives command result', async () => {
  for (const eventFirst of [false, true]) {
    installStorage();
    const h = harness('alice');
    await h.sdk.login('alice', 'synthetic');
    let finish!: (frame: Frame) => void;
    h.setReply(() => new Promise(resolve => { finish = resolve; }));
    const sending = h.sdk.sendMessage(conversation, 'synthetic\0é');
    await tick();
    const pending = h.sdk.storage.getPendingOutbox()[0];
    assert.ok(pending);
    const decoded = decodeQueuedSend(pending, 'alice');
    const event = deliveredEvent(decoded.messageId, pending.clientMessageId, decoded.content);
    const receive = (h.sdk as unknown as { handleIncomingFrame(f: Frame): void }).handleIncomingFrame;
    const ack = result(h.commands[0].header.correlationId);
    new DataView(ack.payload.buffer, ack.payload.byteOffset, ack.payload.byteLength)
      .setBigInt64(1, 42n, false);
    if (eventFirst) receive.call(h.sdk, event);
    finish(ack);
    assert.equal(await sending, decoded.messageId);
    if (!eventFirst) receive.call(h.sdk, event);

    const rows = h.sdk.storage.getMessages(conversation);
    assert.equal(rows.length, 1);
    assert.equal(rows[0].messageId, decoded.messageId);
    assert.equal(rows[0].status, MessageDeliveryStatus.DELIVERED);
    assert.equal(rows[0].seqNumber, 42n);
    assert.equal(rows[0].content, 'synthetic\0é');
    assert.deepEqual(h.sdk.storage.getPendingOutbox(), []);
    receive.call(h.sdk, event);
    assert.equal(h.sdk.storage.getMessages(conversation).length, 1);
  }
});

test('authoritative sequence promotion reorders an existing pending message', () => {
  const storage = new VibeClientStorage();
  const row = (messageId: string, seqNumber: bigint, status: MessageDeliveryStatus) => ({
    messageId, conversationId: conversation, senderId: 'synthetic',
    seqNumber, content: messageId, timestamp: 100, status,
  });
  storage.saveMessage(row('pending', 0n, MessageDeliveryStatus.PENDING_OUTBOX));
  storage.saveMessage(row('earlier', 10n, MessageDeliveryStatus.DELIVERED));
  storage.saveMessage(row('later', 100n, MessageDeliveryStatus.DELIVERED));
  storage.saveMessage(row('pending', 42n, MessageDeliveryStatus.DELIVERED));
  assert.deepEqual(storage.getMessages(conversation).map(m => m.messageId),
    ['earlier', 'pending', 'later']);
  storage.saveMessage(row('pending', 0n, MessageDeliveryStatus.COMMITTED));
  assert.deepEqual(storage.getMessages(conversation).map(m => m.seqNumber), [10n, 42n, 100n]);
  storage.saveMessage(row('later', 9n, MessageDeliveryStatus.READ));
  assert.deepEqual(storage.getMessages(conversation).map(m => m.messageId),
    ['later', 'earlier', 'pending']);
});

test('local storage unavailability is not reported as a remote wire error', async () => {
  const local = installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  h.transport.open = false;
  const errors: number[] = [];
  h.sdk.on('error', code => errors.push(code));
  local.fail = true;
  await h.sdk.sendMessage(conversation, 'retain in memory');
  assert.equal(h.sdk.storage.getPendingOutbox().length, 1);
  assert.deepEqual(errors, [-1]);
});
