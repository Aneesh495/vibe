import assert from 'node:assert/strict';
import test from 'node:test';
import { VibeClient } from '../src/client/client.js';
import { VibeClientStorage, type OutboxItem } from '../src/storage/storage.js';
import { Frame } from '../src/protocol/frame.js';
import { BufferUtil, encodeCommand } from '../src/protocol/payloads.js';
import { encodeSendMessageCommand } from '../src/protocol/commands.js';
import { CommandType, FrameType } from '../src/protocol/types.js';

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
