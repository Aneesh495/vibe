import assert from 'node:assert/strict';
import test from 'node:test';
import { VibeClient } from '../src/client/client.js';
import { VibeClientStorage, decodeQueuedSend, type OutboxItem } from '../src/storage/storage.js';
import { Frame } from '../src/protocol/frame.js';
import { BufferUtil, encodeCommand, decodeMessageSentBody } from '../src/protocol/payloads.js';
import { encodeSendMessageCommand, encodeAddReactionCommand } from '../src/protocol/commands.js';
import { CommandType, ErrorCode, EventType, FrameType, MessageDeliveryStatus } from '../src/protocol/types.js';

const conversation = '00000000-0000-4000-8000-000000000002';
const tick = () => new Promise<void>(resolve => setImmediate(resolve));
class MemoryStorage {
  entries = new Map<string, string>();
  fail = false;
  failRemoval = false;
  getItem(key: string) { return this.entries.get(key) ?? null; }
  setItem(key: string, value: string) {
    if (this.fail) throw new Error('synthetic quota');
    this.entries.set(key, value);
  }
  removeItem(key: string) {
    if (this.failRemoval) throw new Error('synthetic removal quota');
    this.entries.delete(key);
  }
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
function result(cid: bigint, status = 0, seq = 0n, errorCode = 0,
    payload = new Uint8Array()) {
  const bytes = new Uint8Array(23 + payload.length);
  const view = new DataView(bytes.buffer);
  view.setUint8(0, status);
  view.setBigInt64(1, seq, false);
  view.setUint16(17, errorCode, false);
  view.setUint32(19, payload.length, false);
  bytes.set(payload, 23);
  return Frame.create(FrameType.COMMAND_RESULT, cid, bytes);
}
function commandMessage(frame: Frame) {
  const view = new DataView(frame.payload.buffer, frame.payload.byteOffset, frame.payload.byteLength);
  const commandType = view.getUint16(0, false);
  const id = BufferUtil.readString(view, 2);
  const conv = BufferUtil.readUUID(view, id.nextOffset);
  return decodeQueuedSend({
    clientMessageId: id.value, commandType, conversationId: conv.value,
    payload: frame.payload, createdAt: 0, retryCount: 0,
  });
}
function success(frame: Frame, seq = 42n, identity = commandMessage(frame).messageId) {
  return result(frame.header.correlationId, 0, seq, 0, new TextEncoder().encode(identity));
}
function harness(user: string, wsUrl = 'ws://localhost:9000/ws') {
  const sdk = new VibeClient({ wsUrl, deviceId: 'synthetic-device' });
  const transport = { open: true, isOpen() { return this.open; }, send() { return true; } };
  const commands: Frame[] = [];
  let reply: (frame: Frame) => Promise<Frame> = async f => success(f);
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
  const settledScopes: string[] = [];
  h.sdk.on('outboxSettled', (scope:string)=>{ settledScopes.push(scope); });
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
  finish(success(old));
  await tick();
  assert.deepEqual(h.sdk.storage.getPendingOutbox(), bob);
  assert.deepEqual(settledScopes, []);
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
  const restored = storage.getMessages(conversation);
  assert.equal(restored.length, 1);
  assert.equal(restored[0].messageId, decodeQueuedSend(record, 'alice').messageId);
  assert.equal(restored[0].senderId, 'alice');
  assert.equal(restored[0].content, 'synthetic\0é');
  assert.equal(restored[0].status, MessageDeliveryStatus.PENDING_OUTBOX);
});

function deliveredEvent(messageId: string, clientId: string, content: string, seq = 42n, replyTo?: string, badFlag = false, extension?: Uint8Array): Frame {
  const body = new ArrayBuffer(16 + BufferUtil.stringByteLength(clientId) +
    BufferUtil.stringByteLength(content) + 2 + (replyTo ? 16 : 0));
  const view = new DataView(body);
  let offset = BufferUtil.writeUUID(view, 0, messageId);
  offset = BufferUtil.writeString(view, offset, clientId);
  offset = BufferUtil.writeString(view, offset, content);
  view.setUint8(offset++, 0);
  view.setUint8(offset++, badFlag ? 2 : replyTo ? 1 : 0);
  if (replyTo) BufferUtil.writeUUID(view, offset, replyTo);
  const payload = new Uint8Array(body.byteLength + (extension?.length ?? 0));
  payload.set(new Uint8Array(body));
  if(extension)payload.set(extension,body.byteLength);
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
    const ack = success(h.commands[0], 42n);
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

test('malformed or unbound success cannot consume an exact queued send', async () => {
  const variants: Array<[string, (f: Frame) => Frame]> = [
    ['zero sequence', f => success(f, 0n)],
    ['negative sequence', f => success(f, -1n)],
    ['different UUID', f => success(f, 42n, 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa')],
    ['empty identity', f => success(f, 42n, '')],
    ['unknown rejection', f => result(f.header.correlationId, 1, -1n, 0x6abc)],
    ['overload rejection', f => result(f.header.correlationId, 1, -1n, ErrorCode.OVERLOAD_QUEUE_FULL)],
    ['malformed domain rejection', f => result(f.header.correlationId, 1, 0n, ErrorCode.DOMAIN_NOT_A_MEMBER)],
    ['trailing bytes', f => {
      const good = success(f);
      const bytes = new Uint8Array(good.payload.length + 1);
      bytes.set(good.payload);
      return Frame.create(FrameType.COMMAND_RESULT, f.header.correlationId, bytes);
    }],
  ];
  const failures: string[] = [];
  for (const [label, respond] of variants) {
    installStorage();
    const h = harness('alice');
    await h.sdk.login('alice', 'synthetic');
    h.transport.open = false;
    const id = await h.sdk.sendMessage(conversation, label);
    const prior = h.sdk.storage.getPendingOutbox()[0];
    h.transport.open = true;
    h.setReply(async f => respond(f));
    await h.sdk.login('alice', 'synthetic');
    await tick();
    const queued = h.sdk.storage.getPendingOutbox();
    const row = h.sdk.storage.getMessages(conversation).find(m => m.messageId === id);
    if (queued.length !== 1 || row?.status !== MessageDeliveryStatus.PENDING_OUTBOX) {
      failures.push(label);
      continue;
    }
    assert.deepEqual(queued[0].payload, prior.payload);
    h.setReply(async f => success(f, 9n));
    await h.sdk.login('alice', 'synthetic');
    await tick();
    assert.deepEqual(h.sdk.storage.getPendingOutbox(), []);
    assert.equal(h.sdk.storage.getMessages(conversation).find(m => m.messageId === id)?.seqNumber, 9n);
  }
  assert.deepEqual(failures, []);
});
test('durability timeout retains the exact bytes while a specific domain rejection advances the queue', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  h.transport.open = false;
  const a = await h.sdk.sendMessage(conversation, 'rejected membership');
  const b = await h.sdk.sendMessage(conversation, 'later valid send');
  const pending = h.sdk.storage.getPendingOutbox();
  h.transport.open = true;
  h.setReply(async f => result(f.header.correlationId, 1, -1n, ErrorCode.DURABILITY_TIMEOUT));
  await h.sdk.login('alice', 'synthetic');
  await tick();
  assert.equal(h.commands.length, 1);
  assert.deepEqual(h.sdk.storage.getPendingOutbox().map(x => x.payload), pending.map(x => x.payload));
  h.setReply(async f => commandMessage(f).messageId === a
    ? result(f.header.correlationId, 1, -1n, ErrorCode.DOMAIN_NOT_A_MEMBER)
    : success(f, 10n));
  await h.sdk.login('alice', 'synthetic');
  await tick();
  assert.equal(h.commands.length, 3);
  assert.deepEqual(h.commands[1].payload, pending[0].payload);
  assert.deepEqual(h.commands[2].payload, pending[1].payload);
  assert.deepEqual(h.sdk.storage.getPendingOutbox(), []);
  const rows = h.sdk.storage.getMessages(conversation);
  assert.equal(rows.find(m => m.messageId === a)?.status, MessageDeliveryStatus.FAILED);
  assert.equal(rows.find(m => m.messageId === b)?.status, MessageDeliveryStatus.COMMITTED);
});
test('a conflicting receipt cannot consume a previously delivered message', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  let finish!: (frame: Frame) => void;
  h.setReply(() => new Promise(resolve => { finish = resolve; }));
  const sending = h.sdk.sendMessage(conversation, 'authoritative event');
  await tick();
  const pending = h.sdk.storage.getPendingOutbox()[0];
  const decoded = decodeQueuedSend(pending, 'alice');
  const receive = (h.sdk as unknown as { handleIncomingFrame(f: Frame): void }).handleIncomingFrame;
  receive.call(h.sdk, deliveredEvent(decoded.messageId, pending.clientMessageId, decoded.content, 42n));
  finish(success(h.commands[0], 99n));
  await sending;
  assert.equal(h.sdk.storage.getPendingOutbox().length, 1);
  const row = h.sdk.storage.getMessages(conversation)[0];
  assert.equal(row.seqNumber, 42n);
  assert.equal(row.status, MessageDeliveryStatus.DELIVERED);
});

test('a correlated terminal rejection does not downgrade an already delivered row', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  let finish!: (frame: Frame) => void;
  h.setReply(() => new Promise(resolve => { finish = resolve; }));
  const sending = h.sdk.sendMessage(conversation, 'already delivered');
  await tick();
  const pending = h.sdk.storage.getPendingOutbox()[0];
  const decoded = decodeQueuedSend(pending, 'alice');
  const receive = (h.sdk as unknown as { handleIncomingFrame(f: Frame): void }).handleIncomingFrame;
  receive.call(h.sdk, deliveredEvent(decoded.messageId, pending.clientMessageId, decoded.content, 42n));
  finish(result(h.commands[0].header.correlationId, 1, -1n, ErrorCode.DOMAIN_NOT_A_MEMBER));
  await sending;
  assert.deepEqual(h.sdk.storage.getPendingOutbox(), []);
  assert.equal(h.sdk.storage.getMessages(conversation)[0].status, MessageDeliveryStatus.DELIVERED);
  assert.equal(h.sdk.storage.getMessages(conversation)[0].seqNumber, 42n);
});

test('reopening the authenticated browser reconstructs the exact pending rows before transport returns', async () => {
  installStorage();
  const first = harness('alice');
  await first.sdk.login('alice', 'synthetic');
  first.transport.open = false;
  const ids = [
    await first.sdk.sendMessage(conversation, 'first pending'),
    await first.sdk.sendMessage(conversation, 'second pending'),
  ];
  const pending = first.sdk.storage.getPendingOutbox();

  const restored = harness('alice');
  restored.transport.open = false;
  await restored.sdk.login('alice', 'synthetic');
  const expected = pending.map((item, index) => ({
    messageId: ids[index], conversationId: conversation, senderId: 'alice',
    seqNumber: 0n, content: index === 0 ? 'first pending' : 'second pending',
    timestamp: item.createdAt, status: MessageDeliveryStatus.PENDING_OUTBOX,
  }));
  assert.deepEqual(restored.sdk.storage.getMessages(conversation), expected);
  assert.deepEqual(restored.sdk.storage.getPendingOutbox(), pending);
  assert.equal(restored.commands.length, 0);
  await restored.sdk.login('alice', 'synthetic');
  assert.deepEqual(restored.sdk.storage.getMessages(conversation), expected);

  const other = harness('bob');
  other.transport.open = false;
  await other.sdk.login('bob', 'synthetic');
  assert.deepEqual(other.sdk.storage.getMessages(conversation), []);
  assert.deepEqual(other.sdk.storage.getPendingOutbox(), []);

  restored.transport.open = true;
  restored.setReply(async frame => success(frame, 51n + BigInt(ids.indexOf(commandMessage(frame).messageId))));
  await restored.sdk.login('alice', 'synthetic');
  await tick();
  assert.deepEqual(restored.sdk.storage.getPendingOutbox(), []);
  assert.deepEqual(restored.commands.map(frame => frame.payload), pending.map(x => x.payload));
  assert.deepEqual(restored.sdk.storage.getMessages(conversation),
    expected.map((row, index) => ({ ...row, seqNumber: 51n + BigInt(index), status: MessageDeliveryStatus.COMMITTED })));
});

test('browser receipt notification is scoped to a terminal local settlement, not a timeout', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  h.transport.open = false;
  const id = await h.sdk.sendMessage(conversation, 'receipt only');
  const observed: Array<{ scope: string; status: string | undefined; queue: number }> = [];
  h.sdk.on('outboxSettled', (scope: string) => {
    observed.push({ scope, status: h.sdk.storage.getMessages(scope)
      .find(row => row.messageId === id)?.status, queue: h.sdk.storage.getPendingOutbox().length });
  });
  h.transport.open = true;
  h.setReply(async f => result(f.header.correlationId, 1, -1n, ErrorCode.DURABILITY_TIMEOUT));
  await h.sdk.login('alice', 'synthetic');
  await tick();
  assert.deepEqual(observed, []);
  h.setReply(async f => success(f, 12n));
  await h.sdk.login('alice', 'synthetic');
  await tick();
  assert.deepEqual(observed, [{ scope: conversation, status: MessageDeliveryStatus.COMMITTED, queue: 0 }]);
  await h.sdk.login('alice', 'synthetic');
  await tick();
  assert.equal(observed.length, 1);
});

test('terminal domain rejection notifies only current account after exact local removal', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  h.transport.open = false;
  const messageId = await h.sdk.sendMessage(conversation, 'domain rejected');
  const events: Array<[string, string | undefined, number]> = [];
  h.sdk.on('outboxSettled', (scope: string) => {
    events.push([scope,h.sdk.storage.getMessages(scope).find(m=>m.messageId===messageId)?.status,
      h.sdk.storage.getPendingOutbox().length]);
  });
  h.transport.open = true;
  h.setReply(async f => result(f.header.correlationId,1,-1n,ErrorCode.DOMAIN_NOT_A_MEMBER));
  await h.sdk.login('alice', 'synthetic');
  await tick();
  assert.deepEqual(events, [[conversation,MessageDeliveryStatus.FAILED,0]]);
});

test('failed durable receipt removal retains the original ordered outbox and pauses draining', async () => {
  const local = installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  h.transport.open = false;
  const a = await h.sdk.sendMessage(conversation, 'first persistent command');
  const b = await h.sdk.sendMessage(conversation, 'second persistent command');
  const queued = h.sdk.storage.getPendingOutbox();
  const events: string[] = [];
  h.sdk.on('outboxSettled', scope => { events.push(scope); });
  h.transport.open = true;
  h.setReply(async f => {
    local.fail = true; // only after the first actual command reached transport
    local.failRemoval = true;
    return success(f, 51n);
  });
  await h.sdk.login('alice', 'synthetic');
  await tick();
  assert.equal(h.commands.length, 1);
  assert.deepEqual(h.sdk.storage.getPendingOutbox().map(x=>x.payload), queued.map(x=>x.payload));
  assert.deepEqual(events, []);
  assert.equal(h.sdk.storage.getMessages(conversation).find(m=>m.messageId===a)?.status,
    MessageDeliveryStatus.PENDING_OUTBOX);
  const retained = harness('alice');
  retained.transport.open=false;
  await retained.sdk.login('alice','synthetic');
  assert.deepEqual(retained.sdk.storage.getPendingOutbox().map(x=>x.payload), queued.map(x=>x.payload));

  local.fail=false;local.failRemoval=false;
  h.setReply(async f => success(f, commandMessage(f).messageId===a?51n:52n));
  await h.sdk.login('alice','synthetic');
  await tick();
  assert.deepEqual(h.commands.map(f=>f.payload), [queued[0].payload,queued[0].payload,queued[1].payload]);
  assert.deepEqual(h.sdk.storage.getPendingOutbox(), []);
  assert.deepEqual(events,[conversation,conversation]);
  const messages=h.sdk.storage.getMessages(conversation);
  assert.equal(messages.find(m=>m.messageId===a)?.seqNumber,51n);
  assert.equal(messages.find(m=>m.messageId===b)?.seqNumber,52n);
});

test('final persistent delete failure is retried and a never-persisted memory-only send can settle', async () => {
  const local = installStorage();
  const h = harness('alice');
  await h.sdk.login('alice','synthetic');
  h.transport.open=false;
  const pending = await h.sdk.sendMessage(conversation,'last queued');
  h.transport.open=true;
  h.setReply(async f => { local.failRemoval=true; return success(f,9n); });
  await h.sdk.login('alice','synthetic');
  await tick();
  assert.equal(h.sdk.storage.getPendingOutbox().length,1);
  assert.equal(h.sdk.storage.getMessages(conversation).find(m=>m.messageId===pending)?.status,
    MessageDeliveryStatus.PENDING_OUTBOX);
  local.failRemoval=false;
  h.setReply(async f=>success(f,9n));
  await h.sdk.login('alice','synthetic');
  await tick();
  assert.equal(h.sdk.storage.getPendingOutbox().length,0);

  const memoryOnly=harness('bob','ws://localhost:9000/ws?tenant=memory');
  await memoryOnly.sdk.login('bob','synthetic');
  const id=await memoryOnly.sdk.sendMessage(conversation,'memory-only');
  assert.deepEqual(memoryOnly.sdk.storage.getPendingOutbox(),[]);
  assert.equal(memoryOnly.sdk.storage.getMessages(conversation).find(m=>m.messageId===id)?.status,
    MessageDeliveryStatus.COMMITTED);
});

test('SDK announces the optimistic row before any transport receipt', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice','synthetic');
  const queued: Array<[string,string | undefined,number]> = [];
  const settled: string[] = [];
  h.sdk.on('outboxQueued', (scope: string) => {
    queued.push([scope,h.sdk.storage.getMessages(scope)[0]?.status,h.sdk.storage.getPendingOutbox().length]);
  });
  h.sdk.on('outboxSettled', scope=>{settled.push(scope);});
  let finish!: (frame:Frame)=>void;
  h.setReply(()=>new Promise(resolve=>{finish=resolve;}));
  const sending=h.sdk.sendMessage(conversation,'pending visible');
  await tick();
  assert.deepEqual(queued,[[conversation,MessageDeliveryStatus.PENDING_OUTBOX,1]]);
  assert.deepEqual(settled,[]);
  finish(success(h.commands[0],43n));
  await sending;
  assert.deepEqual(settled,[conversation]);
  assert.equal(h.sdk.storage.getMessages(conversation)[0].seqNumber,43n);
});

test('an uncertain browser head blocks new sends until a fresh authenticated generation', async () => {
  for (const failure of ['timeout', 'malformed receipt', 'durable removal'] as const) {
    const local = installStorage();
    const h = harness('alice');
    await h.sdk.login('alice', 'synthetic');
    h.setReply(async frame => {
      if (failure === 'timeout') throw new Error('request timed out');
      if (failure === 'malformed receipt') return success(frame, 0n);
      local.failRemoval = true;
      return success(frame, 71n);
    });
    const first = await h.sdk.sendMessage(conversation, 'uncertain head');
    const head = h.sdk.storage.getPendingOutbox()[0];
    assert.ok(head, failure);
    assert.equal(h.commands.length, 1, failure);
    local.failRemoval = false;
    h.setReply(async frame => success(frame, commandMessage(frame).messageId === first ? 71n : 72n));
    const second = await h.sdk.sendMessage(conversation, 'later tail');
    const pending = h.sdk.storage.getPendingOutbox();
    assert.equal(h.commands.length, 1, failure + ': must not retry in the same authentication');
    assert.equal(pending.length, 2, failure);
    assert.deepEqual(pending[0].payload, head.payload);
    assert.equal(decodeQueuedSend(pending[1], 'alice').messageId, second);
    const reopened = harness('alice');
    reopened.transport.open = false;
    await reopened.sdk.login('alice', 'synthetic');
    assert.deepEqual(reopened.sdk.storage.getPendingOutbox().map(x => x.payload), pending.map(x => x.payload));
    await h.sdk.login('alice', 'synthetic');
    await tick();
    assert.deepEqual(h.commands.map(f => f.payload), [head.payload, head.payload, pending[1].payload]);
    assert.deepEqual(h.sdk.storage.getPendingOutbox(), []);
    assert.deepEqual(h.sdk.storage.getMessages(conversation).map(x => [x.messageId, x.seqNumber]),
      [[first, 71n], [second, 72n]]);
    // Draining is not disabled forever: an ordinary third message succeeds.
    h.setReply(async frame => success(frame, 73n));
    const third = await h.sdk.sendMessage(conversation, 'fresh command');
    assert.equal(h.commands.length, 4);
    assert.equal(commandMessage(h.commands[3]).messageId, third);
    assert.deepEqual(h.sdk.storage.getPendingOutbox(), []);
  }
});

test('same-account browser instances never overwrite distinct queued sends', async () => {
  installStorage();
  const a = harness('alice'), b = harness('alice');
  a.transport.open = b.transport.open = false;
  await Promise.all([a.sdk.login('alice','synthetic'), b.sdk.login('alice','synthetic')]);
  await Promise.all([a.sdk.sendMessage(conversation,'first'), b.sdk.sendMessage(conversation,'second')]);
  const reopened = harness('alice');
  reopened.transport.open = false;
  await reopened.sdk.login('alice','synthetic');
  const contents = reopened.sdk.storage.getPendingOutbox().map(row => decodeQueuedSend(row,'alice').content).sort();
  assert.deepEqual(contents,['first','second']);
});

test('a stale browser cannot resurrect an already settled command while appending', async () => {
  installStorage();
  const a = harness('alice'), b = harness('alice');
  a.transport.open = false;
  await a.sdk.login('alice','synthetic');
  await a.sdk.sendMessage(conversation,'settled');
  b.transport.open = false;
  await b.sdk.login('alice','synthetic');
  assert.equal(b.sdk.storage.getPendingOutbox().length,1);
  a.transport.open = true;
  await (a.sdk as unknown as {drainOutbox():Promise<void>}).drainOutbox();
  assert.equal(a.commands.length,1);
  await b.sdk.sendMessage(conversation,'newer');
  const reopened = harness('alice');
  reopened.transport.open = false;
  await reopened.sdk.login('alice','synthetic');
  assert.deepEqual(reopened.sdk.storage.getPendingOutbox().map(row=>decodeQueuedSend(row,'alice').content),['newer']);
});

test('same-account concurrent drains serialize the real command across browser instances', async () => {
  installStorage();
  const a = harness('alice'), b = harness('alice');
  a.transport.open = false;
  await a.sdk.login('alice','synthetic');
  await a.sdk.sendMessage(conversation,'single-head');
  b.transport.open = false;
  await b.sdk.login('alice','synthetic');
  a.transport.open = b.transport.open = true;
  let resolve: ((frame: Frame)=>void)|undefined;
  a.setReply(frame=>new Promise<Frame>(done=>{resolve=done;}));
  const da=(a.sdk as unknown as {drainOutbox():Promise<void>}).drainOutbox();
  await tick();
  const db=(b.sdk as unknown as {drainOutbox():Promise<void>}).drainOutbox();
  await tick();
  const simultaneous = a.commands.length+b.commands.length;
  assert.ok(resolve);
  resolve(success(a.commands[0]));
  await Promise.all([da,db]);
  assert.equal(simultaneous,1);
  assert.equal(a.commands.length+b.commands.length,1);
  const reopened=harness('alice');
  reopened.transport.open=false;
  await reopened.sdk.login('alice','synthetic');
  assert.deepEqual(reopened.sdk.storage.getPendingOutbox(),[]);
});

test('a send arriving after an empty drain read is drained without reconnect', async () => {
  installStorage();
  const h=harness('alice');
  h.transport.open=false;
  await h.sdk.login('alice','synthetic');
  h.transport.open=true;
  const storage=h.sdk.storage;
  const next=storage.nextSharedOutboxAttempt.bind(storage);
  let emptySeen!: ()=>void, resume!: ()=>void;
  const entered=new Promise<void>(done=>{emptySeen=done;});
  const barrier=new Promise<void>(done=>{resume=done;});
  let first=true;
  storage.nextSharedOutboxAttempt=async()=>{
    const result=await next();
    if(first){first=false;assert.equal(result.item,null);emptySeen();await barrier;}
    return result;
  };
  const draining=(h.sdk as unknown as {drainOutbox():Promise<void>}).drainOutbox();
  await entered;
  const sending=h.sdk.sendMessage(conversation,'raced empty read');
  await tick();
  assert.equal(storage.getPendingOutbox().length,1);
  resume();
  const id=await sending;
  await draining;
  assert.equal(h.commands.length,1);
  assert.deepEqual(storage.getPendingOutbox(),[]);
  assert.equal(storage.getMessages(conversation).find(m=>m.messageId===id)?.status,MessageDeliveryStatus.COMMITTED);
});

test('storage retry preserves exact memory-only command and fresh shared records without network', async()=>{
  const local=installStorage();
  const a=harness('alice'), b=harness('alice');
  a.transport.open=false; b.transport.open=false;
  await a.sdk.login('alice','synthetic');
  local.fail=true;
  await a.sdk.sendMessage(conversation,'memory-only pending');
  const original=a.sdk.storage.getPendingOutbox()[0];
  assert.equal(a.sdk.storage.outboxDurable,false);
  local.fail=false;
  await b.sdk.login('alice','synthetic');
  await b.sdk.sendMessage(conversation,'other context pending');
  const other=b.sdk.storage.getPendingOutbox()[0];
  const statuses:Array<[boolean,number]>=[];
  a.sdk.on('outboxDurability',(durable,pending)=>statuses.push([durable,pending]));
  assert.equal(await a.sdk.retryOutboxStorage(),true);
  assert.deepEqual(statuses,[[true,2]]);
  assert.equal(a.commands.length+b.commands.length,0);
  const restored=harness('alice');restored.transport.open=false;
  await restored.sdk.login('alice','synthetic');
  const queue=restored.sdk.storage.getPendingOutbox();
  assert.equal(queue.length,2);
  assert.deepEqual(queue.find(x=>x.clientMessageId===original.clientMessageId),original);
  assert.deepEqual(queue.find(x=>x.clientMessageId===other.clientMessageId),other);
  assert.equal(restored.sdk.storage.getMessages(conversation).every(x=>x.status===MessageDeliveryStatus.PENDING_OUTBOX),true);
});

test('storage retry never replays an ambiguous remote head or reveals another account',async()=>{
  installStorage();
  const h=harness('alice');
  await h.sdk.login('alice','synthetic');
  h.setReply(async frame=>result(frame.header.correlationId,1,0n));
  await h.sdk.sendMessage(conversation,'uncertain head');
  const before=h.sdk.storage.getPendingOutbox();
  assert.equal(h.commands.length,1);
  assert.equal(await h.sdk.retryOutboxStorage(),true);
  assert.equal(h.commands.length,1);
  assert.deepEqual(h.sdk.storage.getPendingOutbox(),before);
  const other=harness('bob');other.transport.open=false;
  await other.sdk.login('bob','synthetic');
  assert.equal(await other.sdk.retryOutboxStorage(),true);
  assert.equal(other.sdk.storage.pendingOutboxCount,0);
});

function reconnectHarness(user='alice'){
  const h=harness(user);
  const underlying=h.sdk.send.bind(h.sdk);
  const authMethods:number[]=[];
  const frameOrder:FrameType[]=[];
  let tokenGate:((frame:Frame)=>Promise<Frame>)|undefined;
  Object.assign(h.sdk,{
    send(frame:Frame,cid:bigint){
      frameOrder.push(frame.header.type);
      if(frame.header.type===FrameType.HANDSHAKE)
        return Promise.resolve(Frame.create(FrameType.HANDSHAKE_ACK,cid,new Uint8Array()));
      if(frame.header.type===FrameType.AUTHENTICATE){
        const method=frame.payload[0];
        authMethods.push(method);
        if(method===2){
          const view=new DataView(frame.payload.buffer,frame.payload.byteOffset,frame.payload.byteLength);
          const username=BufferUtil.readString(view,1);
          const credential=BufferUtil.readString(view,username.nextOffset);
          assert.equal(username.value,'alice');
          assert.equal(credential.value,'synthetic-session-secret');
          if(tokenGate)return tokenGate(frame);
        }
      }
      return underlying(frame,cid);
    }
  });
  const state=(value:'CLOSED'|'OPEN')=>
    (h.sdk as unknown as {handleStateChange(s:string):void}).handleStateChange(value);
  return {...h,authMethods,frameOrder,state,setTokenGate:(gate:(frame:Frame)=>Promise<Frame>)=>{tokenGate=gate;}};
}

test('socket reconnect negotiates, authenticates the same account and drains exact offline bytes',async()=>{
  installStorage();
  const h=reconnectHarness();
  await h.sdk.login('alice','synthetic');
  h.sdk.storage.saveConversation({conversationId:'damaged-cache-entry',title:'Invalid optional metadata',
    type:'GROUP' as any,createdAt:0,lastSeq:0n,unreadCount:0});

  h.transport.open=false; h.state('CLOSED');
  const id=await h.sdk.sendMessage(conversation,'offline exact signal');
  const queued=h.sdk.storage.getPendingOutbox()[0];
  assert.equal(h.sdk.isSessionAuthenticated,false);
  h.transport.open=true; h.state('OPEN');
  for(let i=0;i<5;i++)await tick();
  assert.deepEqual(h.authMethods,[1,2]);
  assert.deepEqual(h.frameOrder,[FrameType.AUTHENTICATE,FrameType.HANDSHAKE,FrameType.AUTHENTICATE,FrameType.COMMAND]);
  assert.equal(h.commands.length,1);
  assert.deepEqual(h.commands[0].payload,queued.payload);
  assert.equal(h.sdk.storage.getMessages(conversation).find(m=>m.messageId===id)?.status,MessageDeliveryStatus.COMMITTED);
  assert.equal(h.sdk.storage.pendingOutboxCount,0);
});

test('mismatched token resume retains only original queue until same-owner password confirmation',async()=>{
  installStorage();
  const h=reconnectHarness();
  await h.sdk.login('alice','synthetic');
  h.transport.open=false; h.state('CLOSED');
  const id=await h.sdk.sendMessage(conversation,'do not lose memory queue');
  const original=h.sdk.storage.getPendingOutbox();
  h.setUser('bob');
  let required=0;
  h.sdk.on('authenticationRequired',()=>{required++;});
  h.transport.open=true; h.state('OPEN');
  for(let i=0;i<5;i++)await tick();
  assert.equal(required,1);
  assert.equal(h.sdk.isSessionAuthenticated,false);
  assert.equal(h.sdk.canReauthenticate,true);
  assert.deepEqual(h.sdk.storage.getPendingOutbox(),original);
  assert.equal(h.commands.length,0);
  h.setUser('alice');
  assert.equal(await h.sdk.reauthenticate('fresh synthetic password'),true);
  for(let i=0;i<5;i++)await tick();
  assert.deepEqual(h.authMethods,[1,2,1]);
  assert.equal(h.commands.length,1);
  assert.deepEqual(h.commands[0].payload,original[0].payload);
  assert.equal(h.sdk.storage.getMessages(conversation).find(m=>m.messageId===id)?.status,MessageDeliveryStatus.COMMITTED);
});

test('late token response cannot resume a superseded account generation',async()=>{
  installStorage();
  const h=reconnectHarness();
  await h.sdk.login('alice','synthetic');
  h.transport.open=false; h.state('CLOSED');
  await h.sdk.sendMessage(conversation,'alice stranded pending');
  let finish:((f:Frame)=>void)|undefined;
  let originalCid=0n;
  h.setTokenGate(frame=>{originalCid=frame.header.correlationId;return new Promise(resolve=>{finish=resolve;});});
  h.transport.open=true;h.state('OPEN');
  for(let i=0;i<5;i++)await tick();
  assert.ok(finish);
  h.setUser('bob');
  await h.sdk.login('bob','synthetic');
  finish!(auth('alice',originalCid));
  for(let i=0;i<5;i++)await tick();
  assert.equal(h.commands.length,0);
  assert.equal(h.sdk.storage.pendingOutboxCount,0);
  assert.equal(h.sdk.isSessionAuthenticated,true);
});

test('throwing delivery observer cannot reject an already accepted message or block its drain', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice','synthetic');
  const observed: string[] = [];
  h.sdk.on('outboxQueued', () => {throw new Error('fixture observer failure');});
  h.sdk.on('outboxQueued', room => observed.push(room));
  const id=await h.sdk.sendMessage(conversation,'accepted once');
  assert.deepEqual(observed,[conversation]);
  assert.equal(h.commands.length,1);
  assert.equal(h.sdk.storage.getPendingOutbox().length,0);
  assert.equal(h.sdk.storage.getMessages(conversation).find(m=>m.messageId===id)?.status,
    MessageDeliveryStatus.COMMITTED);
});

test('local acceptance option resolves without waiting for a held transport receipt', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice','synthetic');
  let finish!: (frame:Frame)=>void;
  h.setReply(()=>new Promise(resolve=>{finish=resolve;}));
  const id=await h.sdk.sendMessage(conversation,'local acceptance',{waitForDrain:false});
  await tick();
  assert.equal(h.commands.length,1);
  assert.equal(h.sdk.storage.getPendingOutbox().length,1);
  assert.equal(h.sdk.storage.getMessages(conversation).find(m=>m.messageId===id)?.status,
    MessageDeliveryStatus.PENDING_OUTBOX);
  finish(success(h.commands[0],43n));
  for(let i=0;i<10 && h.sdk.storage.getPendingOutbox().length;i++)await tick();
  assert.equal(h.sdk.storage.getPendingOutbox().length,0);
  assert.equal(h.sdk.storage.getMessages(conversation).find(m=>m.messageId===id)?.status,
    MessageDeliveryStatus.COMMITTED);
});

test('initial handshake wait requires matching ACK, rejects closure and ignores stale ACK',async()=>{
  installStorage();
  const h=harness('alice');
  const transition=(state:'OPEN'|'CLOSED')=>
    (h.sdk as unknown as {handleStateChange(s:string):void}).handleStateChange(state);
  let release!: (frame:Frame)=>void;
  h.setReply(()=>new Promise(resolve=>{release=resolve;}));
  transition('OPEN');
  const old=h.sdk.waitForHandshake(1000);
  const stale=h.commands[0]; const releaseStale=release;
  h.transport.open=false;transition('CLOSED');
  await assert.rejects(old,/closed during handshake/);
  h.transport.open=true;transition('OPEN');
  const ready=h.sdk.waitForHandshake(1000);
  const current=h.commands[1];
  // The current offer must be the one whose ACK is accepted.
  assert.notEqual(current.header.correlationId,stale.header.correlationId);
  releaseStale(Frame.create(FrameType.HANDSHAKE_ACK,stale.header.correlationId,new Uint8Array()));
  await tick();
  assert.equal(h.sdk.isHandshakeReady,false);
  release(Frame.create(FrameType.HANDSHAKE_ACK,current.header.correlationId,new Uint8Array()));
  await ready;
  assert.equal(h.sdk.isHandshakeReady,true);
  await h.sdk.waitForHandshake(1000);
});

test('initial negotiation rejects malformed correlation and a bounded timeout',async()=>{
  installStorage();
  const h=harness('alice');
  const transition=(state:'OPEN'|'CLOSED')=>
    (h.sdk as unknown as {handleStateChange(s:string):void}).handleStateChange(state);
  h.setReply(async frame=>Frame.create(FrameType.HANDSHAKE_ACK,frame.header.correlationId+1n,new Uint8Array()));
  transition('OPEN');
  await assert.rejects(h.sdk.waitForHandshake(1000),/handshake rejected/i);
  await assert.rejects(h.sdk.waitForHandshake(1000),/handshake rejected/i);
  assert.equal(h.sdk.isHandshakeReady,false);
  h.transport.open=false;transition('CLOSED');
  h.transport.open=true;h.setReply(()=>new Promise(()=>{}));transition('OPEN');
  await assert.rejects(h.sdk.waitForHandshake(5),/handshake timed out/i);
  assert.equal(h.sdk.isHandshakeReady,false);
});

const replyTarget = '12345678-1234-4567-89ab-1234567890ab';
test('reply target follows the exact Java wire, survives offline reload and commits unchanged', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  h.transport.open = false;
  const id = await h.sdk.sendMessage(conversation, 'reply', {replyToMessageId: replyTarget});
  const pending = h.sdk.storage.getPendingOutbox()[0];
  const expectedTail = [0,1,0x12,0x34,0x56,0x78,0x12,0x34,0x45,0x67,0x89,0xab,0x12,0x34,0x56,0x78,0x90,0xab];
  assert.deepEqual(Array.from(pending.payload.slice(-18)), expectedTail);
  assert.equal(decodeQueuedSend(pending, 'alice').replyToMessageId, replyTarget);
  assert.equal(h.sdk.storage.getMessages(conversation)[0].replyToMessageId, replyTarget);
  const next = harness('alice');
  next.transport.open = false;
  await next.sdk.login('alice', 'synthetic');
  assert.deepEqual(next.sdk.storage.getPendingOutbox()[0].payload, pending.payload);
  assert.equal(next.sdk.storage.getMessages(conversation).find(m => m.messageId === id)?.replyToMessageId, replyTarget);
  next.transport.open = true;
  await (next.sdk as any).drainOutbox();
  assert.deepEqual(next.commands[0].payload, pending.payload);
  assert.equal(next.sdk.storage.getMessages(conversation).find(m => m.messageId === id)?.replyToMessageId, replyTarget);
});
test('reply delivery retains the authoritative target before or after the receipt', async () => {
  for (const eventFirst of [false, true]) {
    installStorage();
    const h = harness('alice');
    await h.sdk.login('alice', 'synthetic');
    let finish!: (frame: Frame) => void;
    h.setReply(() => new Promise(resolve => { finish = resolve; }));
    const sending = h.sdk.sendMessage(conversation, 'reply', {replyToMessageId: replyTarget});
    await tick();
    const pending = h.sdk.storage.getPendingOutbox()[0];
    const decoded = decodeQueuedSend(pending, 'alice');
    const event = deliveredEvent(decoded.messageId, pending.clientMessageId, decoded.content, 42n, replyTarget);
    if (eventFirst) (h.sdk as any).handleIncomingFrame(event);
    finish(success(h.commands[0],42n));
    await sending;
    if (!eventFirst) (h.sdk as any).handleIncomingFrame(event);
    const row = h.sdk.storage.getMessages(conversation)[0];
    assert.equal(row.replyToMessageId, replyTarget);
    assert.equal(row.status, MessageDeliveryStatus.DELIVERED);
    assert.deepEqual(h.sdk.storage.getPendingOutbox(), []);
  }
});
test('invalid reply presence flag does not create or acknowledge a delivered row', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  let acks = 0;
  h.transport.send = () => { acks++; return true; };
  const id = '00000000-0000-4000-8000-000000000099';
  (h.sdk as any).handleIncomingFrame(deliveredEvent(id, 'bad', 'invalid flag', 42n, undefined, true));
  assert.equal(h.sdk.storage.getMessages(conversation).length, 0);
  assert.equal(acks, 0);
});

test('queued replies reject unknown flags and truncated UUIDs', () => {
  for (const flag of [1,2,255]) {
    const record = item();
    record.payload[record.payload.length-1] = flag;
    assert.throws(() => decodeQueuedSend(record,'alice'));
  }
});
test('event reply decoder accepts legacy absence and complete attachment metadata only', () => {
  const id = '00000000-0000-4000-8000-000000000099';
  const prefix = 16 + BufferUtil.stringByteLength('c') + BufferUtil.stringByteLength('body');
  const bytes = new Uint8Array(prefix + 1);
  const v = new DataView(bytes.buffer);
  let off = BufferUtil.writeUUID(v,0,id);
  off = BufferUtil.writeString(v,off,'c');
  off = BufferUtil.writeString(v,off,'body');
  v.setUint8(off,0);
  assert.deepEqual(decodeMessageSentBody(bytes),{messageId:id,clientMessageId:'c',content:'body'});
  const bad = new Uint8Array(prefix+2);
  bad.set(bytes); bad[prefix+1] = 1;
  assert.throws(() => decodeMessageSentBody(bad));
  const attachment = new Uint8Array(prefix + 1 + 16 + BufferUtil.stringByteLength('f') +
    BufferUtil.stringByteLength('text/plain') + 13 + 17);
  attachment.set(bytes);
  const av = new DataView(attachment.buffer);
  off = prefix;
  av.setUint8(off++,1);
  off = BufferUtil.writeUUID(av,off,id);
  off = BufferUtil.writeString(av,off,'f');
  off = BufferUtil.writeString(av,off,'text/plain');
  av.setBigInt64(off,5n,false);
  av.setUint32(off+8,0,false);
  av.setUint8(off+12,1);
  off += 13;
  av.setUint8(off++,1);
  BufferUtil.writeUUID(av,off,replyTarget);
  assert.equal(decodeMessageSentBody(attachment).replyToMessageId,replyTarget);
  assert.throws(() => decodeMessageSentBody(attachment.slice(0,-1)));
  assert.throws(() => decodeMessageSentBody(Uint8Array.from([...attachment,0])));
});


const reactionMessage = '00000000-0000-4000-8000-000000000003';
const reactionEmoji = '👍';
function reactionFrame(type: EventType, seq: bigint, user = 'bob',
    msgId = reactionMessage, conv = conversation, malformed = false) {
  const body = new ArrayBuffer(16 + BufferUtil.stringByteLength(reactionEmoji) + (malformed ? 1 : 0));
  const view = new DataView(body);
  BufferUtil.writeString(view, BufferUtil.writeUUID(view, 0, msgId), reactionEmoji);
  const payload = new Uint8Array(body);
  const outer = new DataView(new ArrayBuffer(16 + 8 + 16 + 2 +
    BufferUtil.stringByteLength(user) + 8 + BufferUtil.bytesLength(payload)));
  let at = BufferUtil.writeUUID(outer, 0, conv);
  outer.setBigInt64(at, seq, false); at += 8;
  at = BufferUtil.writeUUID(outer, at, 'dddddddd-dddd-4ddd-8ddd-dddddddddddd');
  outer.setUint16(at, type, false); at += 2;
  at = BufferUtil.writeString(outer, at, user);
  outer.setBigInt64(at, 1234n, false);
  BufferUtil.writeBytes(outer, at + 8, payload);
  return Frame.create(FrameType.CONVERSATION_EVENT, 0n, new Uint8Array(outer.buffer));
}
function reactionParent(storage: VibeClientStorage) {
  storage.saveMessage({messageId: reactionMessage, conversationId: conversation, senderId: 'alice',
    seqNumber: 10n, content: 'known parent', timestamp: 1, status: MessageDeliveryStatus.DELIVERED});
}
test('reaction command body matches independent Java message-then-conversation UUID layout', () => {
  const bytes = encodeAddReactionCommand({
    commandId: 'ffffffff-ffff-4fff-8fff-ffffffffffff', timestamp: 9n,
    callerUserId: 'alice', callerDeviceId: 'dev', clientMessageId: 'reaction-test',
    conversationId: conversation, messageId: reactionMessage, emoji: reactionEmoji,
  });
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  assert.equal(view.getUint16(0, false), CommandType.ADD_REACTION);
  let at = 26;
  for (const expected of ['alice', 'dev', 'reaction-test']) {
    const decoded = BufferUtil.readString(view, at);
    assert.equal(decoded.value, expected); at = decoded.nextOffset;
  }
  assert.equal(BufferUtil.readUUID(view, at).value, reactionMessage);
  assert.equal(BufferUtil.readUUID(view, at + 16).value, conversation);
  const emoji = BufferUtil.readString(view, at + 32);
  assert.equal(emoji.value, reactionEmoji);
  assert.equal(emoji.nextOffset, bytes.length);
});

test('live reaction events update scoped known parents and retain removal tombstones', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  reactionParent(h.sdk.storage);
  const receive = (h.sdk as unknown as {handleIncomingFrame(f: Frame): void}).handleIncomingFrame;
  const row = () => h.sdk.storage.getMessages(conversation)[0];
  const acks: Frame[] = [];
  Object.assign(h.transport, {send(frame: Frame) {acks.push(frame); return true;}});
  receive.call(h.sdk, reactionFrame(EventType.REACTION_ADDED, 20n));
  assert.deepEqual(row().reactions?.[reactionEmoji], ['bob']);
  receive.call(h.sdk, reactionFrame(EventType.REACTION_ADDED, 20n));
  assert.deepEqual(row().reactions?.[reactionEmoji], ['bob']);
  receive.call(h.sdk, reactionFrame(EventType.REACTION_ADDED, 21n, 'alice'));
  receive.call(h.sdk, reactionFrame(EventType.REACTION_REMOVED, 22n, 'bob'));
  receive.call(h.sdk, reactionFrame(EventType.REACTION_ADDED, 20n));
  assert.deepEqual(row().reactions?.[reactionEmoji], ['alice']);
  reactionParent(h.sdk.storage); // message replay cannot erase live reaction state
  assert.deepEqual(row().reactions?.[reactionEmoji], ['alice']);
  const beforeInvalid = acks.length;
  receive.call(h.sdk, reactionFrame(EventType.REACTION_ADDED, 100n, 'bob',
    reactionMessage, conversation, true));
  assert.deepEqual(row().reactions?.[reactionEmoji], ['alice']);
  receive.call(h.sdk, reactionFrame(EventType.REACTION_ADDED, 101n, 'bob', reactionMessage,
    '00000000-0000-4000-8000-000000000004'));
  assert.deepEqual(row().reactions?.[reactionEmoji], ['alice']);
  assert.equal(acks.length, beforeInvalid);
  assert.equal(beforeInvalid, 5);
});


function checkReactionCommand(frame: Frame, type: CommandType) {
  const v = new DataView(frame.payload.buffer, frame.payload.byteOffset, frame.payload.byteLength);
  assert.equal(v.getUint16(0, false), type);
  const id = BufferUtil.readString(v, 2);
  const conv = BufferUtil.readUUID(v, id.nextOffset);
  assert.equal(conv.value, conversation);
  const inner = BufferUtil.readBytes(v, conv.nextOffset);
  assert.equal(inner.nextOffset, frame.payload.length);
  const body = new DataView(inner.value.buffer);
  assert.equal(body.getUint16(0, false), type);
  let at = 26;
  for (const wanted of ['alice', 'synthetic-device', id.value]) {
    const value = BufferUtil.readString(body, at);
    assert.equal(value.value, wanted); at = value.nextOffset;
  }
  assert.equal(BufferUtil.readUUID(body, at).value, reactionMessage);
  assert.equal(BufferUtil.readUUID(body, at + 16).value, conversation);
  assert.equal(BufferUtil.readString(body, at + 32).value, reactionEmoji);
  assert.equal(BufferUtil.readString(body, at + 32).nextOffset, body.byteLength);
  return id.value;
}

test('reaction commands require exact successful receipt and never overwrite newer delivery', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  reactionParent(h.sdk.storage);
  let finish!: (f: Frame) => void;
  h.setReply(() => new Promise(resolve => { finish = resolve; }));
  const adding = h.sdk.addReaction(conversation, reactionMessage, reactionEmoji);
  await tick();
  const first = h.commands[0];
  const firstId = checkReactionCommand(first, CommandType.ADD_REACTION);
  assert.equal(h.sdk.storage.getMessages(conversation)[0].reactions, undefined);
  const receive = (h.sdk as unknown as {handleIncomingFrame(f: Frame): void}).handleIncomingFrame;
  receive.call(h.sdk, reactionFrame(EventType.REACTION_REMOVED, 22n, 'alice'));
  finish(result(first.header.correlationId, 0, 21n, 0, new TextEncoder().encode('OK')));
  await adding;
  assert.equal(h.sdk.storage.getMessages(conversation)[0].reactions?.[reactionEmoji], undefined);
  const addingAgain = h.sdk.addReaction(conversation, reactionMessage, reactionEmoji);
  await tick();
  const second = h.commands[1];
  assert.notEqual(checkReactionCommand(second, CommandType.ADD_REACTION), firstId);
  finish(result(second.header.correlationId, 0, 23n, 0, new TextEncoder().encode('OK')));
  await addingAgain;
  assert.deepEqual(h.sdk.storage.getMessages(conversation)[0].reactions?.[reactionEmoji], ['alice']);
  const removing = h.sdk.removeReaction(conversation, reactionMessage, reactionEmoji);
  await tick();
  const third = h.commands[2];
  checkReactionCommand(third, CommandType.REMOVE_REACTION);
  finish(result(third.header.correlationId, 0, 24n, 0, new TextEncoder().encode('OK')));
  await removing;
  assert.equal(h.sdk.storage.getMessages(conversation)[0].reactions?.[reactionEmoji], undefined);
});

test('reaction rejection, malformed result and changed authentication scope cannot mutate rows', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  reactionParent(h.sdk.storage);
  const alice = h.sdk.storage;
  for (const reply of [
    (f: Frame) => result(f.header.correlationId, 1, -1n, ErrorCode.DOMAIN_NOT_A_MEMBER),
    (f: Frame) => result(f.header.correlationId, 0, 11n, 0, new TextEncoder().encode('WRONG')),
    (f: Frame) => result(f.header.correlationId + 1n, 0, 11n, 0, new TextEncoder().encode('OK')),
    (f: Frame) => result(f.header.correlationId, 0, 10n, 0, new TextEncoder().encode('OK')),
  ]) {
    h.setReply(async f => reply(f));
    await assert.rejects(h.sdk.addReaction(conversation, reactionMessage, reactionEmoji));
    assert.equal(alice.getMessages(conversation)[0].reactions, undefined);
  }
  h.transport.open = false;
  await assert.rejects(h.sdk.addReaction(conversation, reactionMessage, reactionEmoji));
  h.transport.open = true;
  let finish!: (f: Frame) => void;
  h.setReply(() => new Promise(resolve => { finish = resolve; }));
  const late = h.sdk.addReaction(conversation, reactionMessage, reactionEmoji);
  await tick();
  const last = h.commands.at(-1)!;
  h.setUser('bob');
  await h.sdk.login('bob', 'synthetic');
  finish(result(last.header.correlationId, 0, 30n, 0, new TextEncoder().encode('OK')));
  await assert.rejects(late);
  assert.equal(alice.getMessages(conversation)[0].reactions, undefined);
  assert.deepEqual(h.sdk.storage.getMessages(conversation), []);
});

test('reaction object keys are isolated and conflicting equal versions cannot change state', () => {
  const storage = new VibeClientStorage();
  reactionParent(storage);
  assert.equal(storage.applyReaction(conversation, reactionMessage, '__proto__', 'alice', 12n, true), true);
  assert.deepEqual(storage.getMessages(conversation)[0].reactions?.['__proto__'], ['alice']);
  assert.equal(storage.applyReaction(conversation, reactionMessage, '__proto__', 'alice', 12n, false), false);
  assert.deepEqual(storage.getMessages(conversation)[0].reactions?.['__proto__'], ['alice']);
});

function reactionSnapshotFrame(seq: bigint, actors: [string,string][], malformed = false, unavailable = false, cid=0n, parent=reactionMessage) {
  const payload = new Uint8Array(19 + actors.reduce((n,[emoji,user]) =>
    n + BufferUtil.stringByteLength(emoji) + BufferUtil.stringByteLength(user), 0) + (malformed ? 1 : 0));
  const body = new DataView(payload.buffer);
  let at = BufferUtil.writeUUID(body, 0, parent);
  body.setUint8(at++, unavailable ? 1 : 0);
  body.setUint16(at, actors.length, false); at += 2;
  for (const [emoji,user] of actors) {
    at = BufferUtil.writeString(body, at, emoji);
    at = BufferUtil.writeString(body, at, user);
  }
  const outer = new DataView(new ArrayBuffer(16 + 8 + 16 + 2 + 2 + 8 + BufferUtil.bytesLength(payload)));
  at = BufferUtil.writeUUID(outer, 0, conversation);
  outer.setBigInt64(at, seq, false); at += 8;
  at = BufferUtil.writeUUID(outer, at, 'dddddddd-dddd-4ddd-8ddd-dddddddddddd');
  outer.setUint16(at, 10, false); at += 2;
  at = BufferUtil.writeString(outer, at, '');
  outer.setBigInt64(at, 1234n, false);
  BufferUtil.writeBytes(outer, at + 8, payload);
  return Frame.create(FrameType.CONVERSATION_EVENT, cid, new Uint8Array(outer.buffer));
}

test('resubscribe explicitly requests reaction state for cached parent before cursor', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  reactionParent(h.sdk.storage);
  const frames: Frame[] = [];
  Object.assign(h.transport, {send(frame: Frame) {frames.push(frame); return true;}});
  h.sdk.subscribe(conversation, 30n);
  const frame = frames.find(f => f.header.type === FrameType.SUBSCRIBE)!;
  const view = new DataView(frame.payload.buffer, frame.payload.byteOffset, frame.payload.byteLength);
  assert.equal(view.byteLength, 46);
  assert.equal(view.getUint16(28, false), 1);
  assert.equal(BufferUtil.readUUID(view, 30).value, reactionMessage);
});

test('authoritative snapshot repairs missed removal and addition without reverting newer live events', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  reactionParent(h.sdk.storage);
  const receive = (h.sdk as unknown as {handleIncomingFrame(f: Frame): void}).handleIncomingFrame;
  const row = () => h.sdk.storage.getMessages(conversation)[0];
  const acks: Frame[] = [];
  Object.assign(h.transport, {send(frame: Frame) {acks.push(frame); return true;}});
  receive.call(h.sdk, reactionFrame(EventType.REACTION_ADDED, 20n, 'bob'));
  receive.call(h.sdk, reactionFrame(EventType.REACTION_REMOVED, 31n, 'carol'));
  receive.call(h.sdk, reactionFrame(EventType.REACTION_ADDED, 32n, 'dave'));
  const before = acks.length;
  receive.call(h.sdk, reactionSnapshotFrame(30n, [[reactionEmoji,'alice'],[reactionEmoji,'carol']]));
  assert.deepEqual([...row().reactions?.[reactionEmoji] ?? []].sort(), ['alice','dave']);
  assert.equal(acks.length, before);
  receive.call(h.sdk, reactionFrame(EventType.REACTION_ADDED, 25n, 'bob'));
  receive.call(h.sdk, reactionSnapshotFrame(29n, [[reactionEmoji,'bob']]));
  receive.call(h.sdk, reactionSnapshotFrame(33n, [[reactionEmoji,'bob']], true));
  assert.deepEqual([...row().reactions?.[reactionEmoji] ?? []].sort(), ['alice','dave']);
});

test('unavailable snapshot marks retained reactions stale without acknowledging or erasing them', async () => {
  installStorage();
  const h = harness('alice');
  await h.sdk.login('alice', 'synthetic');
  reactionParent(h.sdk.storage);
  const receive = (h.sdk as unknown as {handleIncomingFrame(f: Frame): void}).handleIncomingFrame;
  const row = () => h.sdk.storage.getMessages(conversation)[0] as
    ReturnType<VibeClientStorage['getMessages']>[number] & {reactionsUnavailable?: boolean};
  const acks: Frame[] = [];
  Object.assign(h.transport, {send(frame: Frame) {acks.push(frame); return true;}});
  receive.call(h.sdk, reactionFrame(EventType.REACTION_ADDED, 20n, 'bob'));
  const before = acks.length;
  receive.call(h.sdk, reactionSnapshotFrame(40n, [], false, true));
  assert.equal(row().reactionsUnavailable, true);
  assert.deepEqual(row().reactions?.[reactionEmoji], ['bob']);
  assert.equal(acks.length, before);
  reactionParent(h.sdk.storage); // a message replay must not erase stale status
  assert.equal(row().reactionsUnavailable, true);
  receive.call(h.sdk, reactionSnapshotFrame(35n, []));
  assert.equal(row().reactionsUnavailable, true);
  assert.deepEqual(row().reactions?.[reactionEmoji], ['bob']);
  receive.call(h.sdk, reactionSnapshotFrame(41n, []));
  assert.equal(row().reactionsUnavailable, false);
  assert.equal(row().reactions?.[reactionEmoji], undefined);
  receive.call(h.sdk, reactionSnapshotFrame(40n, [], false, true));
  assert.equal(row().reactionsUnavailable, false);
});

test('selected older parent refresh requires a negotiated capability and never replays messages', async () => {
  installStorage();
  const h=harness('alice');
  const handshake=(h.sdk as unknown as {sendHandshake():void}).sendHandshake;
  // Old server ACK has no granted capability, even though the client requests it.
  h.setReply(async f=>Frame.create(FrameType.HANDSHAKE_ACK,f.header.correlationId,new Uint8Array(38)));
  handshake.call(h.sdk); await tick();
  await h.sdk.login('alice','synthetic');
  reactionParent(h.sdk.storage);
  const sent:Frame[]=[];
  Object.assign(h.transport,{send(frame:Frame){sent.push(frame);return true;}});
  assert.equal(h.sdk.canRefreshReactions,false);
  assert.throws(()=>h.sdk.refreshReactions(conversation,reactionMessage));
  assert.equal(sent.length,0);
  h.setReply(async f=>{
    const bytes=new Uint8Array(42);
    const view=new DataView(bytes.buffer);
    view.setUint16(20,16,false); view.setUint32(38,0x100,false);
    return Frame.create(FrameType.HANDSHAKE_ACK,f.header.correlationId,bytes);
  });
  handshake.call(h.sdk); await tick();
  assert.equal(h.sdk.canRefreshReactions,false);
  assert.throws(()=>h.sdk.refreshReactions(conversation,reactionMessage));
  h.setReply(async f=>{
    const bytes=new Uint8Array(42);
    const view=new DataView(bytes.buffer);
    view.setUint16(20,16,false); view.setUint32(38,0x300,false);
    return Frame.create(FrameType.HANDSHAKE_ACK,f.header.correlationId,bytes);
  });
  handshake.call(h.sdk); await tick();
  assert.equal(h.sdk.canRefreshReactions,true);
  for(let i=0;i<105;i++)h.sdk.storage.saveMessage({
    messageId:'22222222-2222-4222-8222-'+i.toString(16).padStart(12,'0'),conversationId:conversation,
    senderId:'alice',seqNumber:BigInt(11+i),content:'newer',timestamp:1,status:MessageDeliveryStatus.DELIVERED,
  });
  h.sdk.subscribe(conversation,120n);
  const ordinary=new DataView(sent.at(-1)!.payload.buffer);
  assert.equal(ordinary.getUint16(28,false),100);
  assert.notEqual(BufferUtil.readUUID(ordinary,30).value,reactionMessage);
  const pending=h.sdk.refreshReactions(conversation,reactionMessage);
  const selected=sent.at(-1)!;
  const view=new DataView(selected.payload.buffer,selected.payload.byteOffset,selected.payload.byteLength);
  assert.equal(selected.header.type,FrameType.SUBSCRIBE);
  assert.ok(selected.header.correlationId<0n);
  assert.equal(view.byteLength,46);
  assert.equal(view.getBigInt64(16,false),0n);
  assert.equal(view.getUint32(24,false),0);
  assert.equal(view.getUint16(28,false),0x8001);
  assert.equal(BufferUtil.readUUID(view,30).value,reactionMessage);
  assert.throws(()=>h.sdk.refreshReactions(conversation,reactionMessage),/pending/);
  const receive=(h.sdk as unknown as {handleIncomingFrame(f:Frame):void}).handleIncomingFrame;
  receive.call(h.sdk,reactionSnapshotFrame(150n,[[reactionEmoji,'bob']],false,false,selected.header.correlationId));
  assert.equal(await pending,'complete');
  const same=h.sdk.refreshReactions(conversation,reactionMessage);
  receive.call(h.sdk,reactionSnapshotFrame(150n,[[reactionEmoji,'bob']],false,false,sent.at(-1)!.header.correlationId));
  assert.equal(await same,'complete');
  const conflicting=h.sdk.refreshReactions(conversation,reactionMessage);
  receive.call(h.sdk,reactionSnapshotFrame(150n,[],false,false,sent.at(-1)!.header.correlationId));
  await assert.rejects(conflicting,/Stale/);
  assert.deepEqual(h.sdk.storage.getMessages(conversation).find(m=>m.messageId===reactionMessage)?.reactions?.[reactionEmoji],['bob']);
  const wrong=h.sdk.refreshReactions(conversation,reactionMessage);
  receive.call(h.sdk,reactionSnapshotFrame(151n,[],false,false,sent.at(-1)!.header.correlationId,
    'ffffffff-ffff-4fff-8fff-ffffffffffff'));
  await assert.rejects(wrong,/parent mismatch/);
  const stale=h.sdk.refreshReactions(conversation,reactionMessage);
  receive.call(h.sdk,reactionSnapshotFrame(149n,[],false,false,sent.at(-1)!.header.correlationId));
  await assert.rejects(stale,/Stale/);
  const unavailable=h.sdk.refreshReactions(conversation,reactionMessage);
  receive.call(h.sdk,reactionSnapshotFrame(152n,[],false,true,sent.at(-1)!.header.correlationId));
  assert.equal(await unavailable,'unavailable');
  assert.deepEqual(h.sdk.storage.getMessages(conversation).find(m=>m.messageId===reactionMessage)?.reactions?.[reactionEmoji],['bob']);
  const previousId=sent.at(-1)!.header.correlationId;
  receive.call(h.sdk,reactionSnapshotFrame(153n,[],false,false,previousId));
  assert.equal(h.sdk.storage.getMessages(conversation).find(m=>m.messageId===reactionMessage)?.reactionsUnavailable,true);
  h.sdk.config.ackTimeoutMs=20;
  const timeout=h.sdk.refreshReactions(conversation,reactionMessage);
  const timedOutId=sent.at(-1)!.header.correlationId;
  await assert.rejects(timeout,/timed out/);
  receive.call(h.sdk,reactionSnapshotFrame(154n,[],false,false,timedOutId));
  let lateErrors=0;
  h.sdk.on('error',()=>{lateErrors++;});
  receive.call(h.sdk,Frame.create(FrameType.ERROR,timedOutId,new Uint8Array()));
  assert.equal(lateErrors,0);
  assert.equal(h.sdk.storage.getMessages(conversation).find(m=>m.messageId===reactionMessage)?.reactionsUnavailable,true);
  const switching=h.sdk.refreshReactions(conversation,reactionMessage);
  const switchingId=sent.at(-1)!.header.correlationId;
  const rejectedScope=assert.rejects(switching,/scope changed/);
  h.setUser('bob'); await h.sdk.login('bob','synthetic'); await rejectedScope;
  receive.call(h.sdk,reactionSnapshotFrame(155n,[[reactionEmoji,'alice']],false,false,switchingId));
  assert.equal(h.sdk.storage.getMessages(conversation).length,0);
  assert.throws(()=>h.sdk.refreshReactions(conversation,'ffffffff-ffff-4fff-8fff-ffffffffffff'));
  h.transport.open=false;
  assert.throws(()=>h.sdk.refreshReactions(conversation,reactionMessage));
});

function mutationFrame(seq:bigint,content:string|null,sender='alice',parent=reactionMessage,malformed=false) {
  const bytes=new Uint8Array(16+(content===null?0:BufferUtil.stringByteLength(content))+(malformed?1:0));
  const body=new DataView(bytes.buffer);
  let at=BufferUtil.writeUUID(body,0,parent);
  if(content!==null)BufferUtil.writeString(body,at,content);
  const outer=new DataView(new ArrayBuffer(16+8+16+2+BufferUtil.stringByteLength(sender)+8+BufferUtil.bytesLength(bytes)));
  at=BufferUtil.writeUUID(outer,0,conversation);
  outer.setBigInt64(at,seq,false);at+=8;
  at=BufferUtil.writeUUID(outer,at,'dddddddd-dddd-4ddd-8ddd-dddddddddddd');
  outer.setUint16(at,content===null?EventType.MESSAGE_DELETED:EventType.MESSAGE_EDITED,false);at+=2;
  at=BufferUtil.writeString(outer,at,sender);outer.setBigInt64(at,1234n,false);
  BufferUtil.writeBytes(outer,at+8,bytes);
  return Frame.create(FrameType.CONVERSATION_EVENT,0n,new Uint8Array(outer.buffer));
}

test('live message mutation is author-scoped, versioned and terminal on deletion',async()=>{
  installStorage();
  const h=harness('alice');
  await h.sdk.login('alice','synthetic');
  reactionParent(h.sdk.storage);
  const receive=(h.sdk as unknown as {handleIncomingFrame(f:Frame):void}).handleIncomingFrame;
  const row=()=>h.sdk.storage.getMessages(conversation)[0];
  const sent:Frame[]=[];
  Object.assign(h.transport,{send(frame:Frame){sent.push(frame);return true;}});
  receive.call(h.sdk,mutationFrame(11n,'forged','other'));
  receive.call(h.sdk,mutationFrame(12n,'unknown','alice','ffffffff-ffff-4fff-8fff-ffffffffffff'));
  receive.call(h.sdk,mutationFrame(13n,'malformed','alice',reactionMessage,true));
  assert.equal(sent.length,0);
  assert.equal(row().content,'known parent');
  receive.call(h.sdk,mutationFrame(20n,'Edited'));
  assert.equal(row().content,'Edited');
  assert.equal(row().seqNumber,10n);
  assert.equal(row().edited,true);
  assert.equal(sent.length,1);
  receive.call(h.sdk,mutationFrame(19n,'Stale'));
  assert.equal(row().content,'Edited');
  const beforeConflict=sent.length;
  receive.call(h.sdk,mutationFrame(20n,'Conflicting'));
  assert.equal(sent.length,beforeConflict);
  receive.call(h.sdk,deliveredEvent(reactionMessage,'original','known parent',10n));
  assert.equal(row().content,'Edited');
  receive.call(h.sdk,reactionFrame(EventType.REACTION_ADDED,21n,'bob'));
  assert.deepEqual(row().reactions?.[reactionEmoji],['bob']);
  receive.call(h.sdk,mutationFrame(22n,null,'owner'));
  assert.equal(row().content,'[Message deleted]');
  assert.equal(row().deleted,true);
  assert.equal(row().seqNumber,10n);
  assert.deepEqual(row().reactions,{});
  const afterDelete=sent.length;
  receive.call(h.sdk,mutationFrame(23n,'Resurrect'));
  receive.call(h.sdk,mutationFrame(22n,null,'forged-owner'));
  receive.call(h.sdk,reactionFrame(EventType.REACTION_ADDED,24n,'bob'));
  receive.call(h.sdk,reactionSnapshotFrame(25n,[[reactionEmoji,'bob']]));
  assert.equal(sent.length,afterDelete);
  assert.equal(row().deleted,true);
  assert.deepEqual(row().reactions,{});
  receive.call(h.sdk,mutationFrame(22n,null,'owner'));
  assert.equal(sent.length,afterDelete+1);
  reactionParent(h.sdk.storage);
  assert.equal(row().content,'[Message deleted]');
  assert.equal(row().deleted,true);
});


function selectedContentFrame(cid:bigint,content:string|null,seq=20n, sender='alice',
    actor='alice',parent=reactionMessage,sendSeq=10n,reply?:string) {
  const text=content??'';
  const buf=new ArrayBuffer(66+BufferUtil.stringByteLength(sender)+BufferUtil.stringByteLength(actor)+
    BufferUtil.stringByteLength(text)+(reply?16:0));
  const v=new DataView(buf);
  BufferUtil.writeUUID(v,0,conversation);
  BufferUtil.writeUUID(v,16,parent);
  v.setBigInt64(32,sendSeq,false);v.setBigInt64(40,seq,false);v.setBigInt64(48,100n,false);
  v.setBigInt64(56,1234n,false);
  let at=BufferUtil.writeString(v,64,sender);
  at=BufferUtil.writeString(v,at,actor);
  v.setUint8(at++,reply?1:0);
  if(reply)at=BufferUtil.writeUUID(v,at,reply);
  v.setUint8(at++,content===null?1:0);
  BufferUtil.writeString(v,at,text);
  return Frame.create(FrameType.CONTENT_SNAPSHOT_RESULT,cid,new Uint8Array(buf));
}
function selectedUnavailable(cid:bigint){
  const b=new ArrayBuffer(2+BufferUtil.stringByteLength('Content snapshot unavailable')+4);
  const v=new DataView(b);v.setUint16(0,ErrorCode.DOMAIN_MESSAGE_NOT_FOUND,false);
  BufferUtil.writeBytes(v,BufferUtil.writeString(v,2,'Content snapshot unavailable'),new Uint8Array());
  return Frame.create(FrameType.ERROR,cid,new Uint8Array(b));
}

test('selected message content recovery scopes edits, deletion and never acknowledges the watermark',async()=>{
  installStorage();
  const h=harness('alice');
  const handshake=(h.sdk as unknown as {sendHandshake():void}).sendHandshake;
  await h.sdk.login('alice','synthetic');
  reactionParent(h.sdk.storage);
  const sent:Frame[]=[];
  Object.assign(h.transport,{send(frame:Frame){sent.push(frame);return true;}});
  assert.throws(()=>h.sdk.refreshMessageContent(conversation,reactionMessage));
  h.setReply(async f=>{
    const bytes=new Uint8Array(42),v=new DataView(bytes.buffer);
    v.setUint16(20,16,false);v.setUint32(38,0x400,false);
    assert.equal(new DataView(f.payload.buffer,f.payload.byteOffset,f.payload.byteLength).getUint32(f.payload.length-4,false)&0x400,0x400);
    return Frame.create(FrameType.HANDSHAKE_ACK,f.header.correlationId,bytes);
  });
  handshake.call(h.sdk);await tick();
  assert.equal(h.sdk.canRefreshContent,true);
  const receive=(h.sdk as unknown as {handleIncomingFrame(f:Frame):void}).handleIncomingFrame;
  const row=()=>h.sdk.storage.getMessages(conversation)[0];
  let mutations=0;h.sdk.on('messageMutated',()=>{mutations++;});
  const edit=h.sdk.refreshMessageContent(conversation,reactionMessage);
  const request=sent.at(-1)!;const cid=request.header.correlationId;
  assert.equal(request.header.type,FrameType.CONTENT_SNAPSHOT_REQUEST);
  assert.equal(request.payload.length,32);assert.ok(cid<0n);
  assert.throws(()=>h.sdk.refreshMessageContent(conversation,reactionMessage),/pending/);
  receive.call(h.sdk,selectedContentFrame(cid,'offline edit'));
  assert.equal(await edit,'applied');assert.equal(row().content,'offline edit');assert.equal(row().seqNumber,10n);
  assert.equal(mutations,1);assert.equal(sent.length,1);
  const same=h.sdk.refreshMessageContent(conversation,reactionMessage);
  receive.call(h.sdk,selectedContentFrame(sent.at(-1)!.header.correlationId,'offline edit'));
  assert.equal(await same,'known');assert.equal(mutations,1);
  for(const bad of [
    (id:bigint)=>selectedContentFrame(id,'stale',19n),
    (id:bigint)=>selectedContentFrame(id,'conflict',20n),
    (id:bigint)=>selectedContentFrame(id,'wrong sender',22n,'bob'),
    (id:bigint)=>selectedContentFrame(id,'wrong send',22n,'alice','alice',reactionMessage,11n),
    (id:bigint)=>selectedContentFrame(id,'wrong parent',22n,'alice','alice','ffffffff-ffff-4fff-8fff-ffffffffffff'),
    (id:bigint)=>selectedContentFrame(id,'wrong reply',22n,'alice','alice',reactionMessage,10n,'ffffffff-ffff-4fff-8fff-ffffffffffff'),
    (id:bigint)=>Frame.create(FrameType.CONTENT_SNAPSHOT_RESULT,id,new Uint8Array(72)),
  ]){
    const pending=h.sdk.refreshMessageContent(conversation,reactionMessage);
    receive.call(h.sdk,bad(sent.at(-1)!.header.correlationId));
    await assert.rejects(pending);assert.equal(row().content,'offline edit');
  }
  const unavailable=h.sdk.refreshMessageContent(conversation,reactionMessage);
  receive.call(h.sdk,selectedUnavailable(sent.at(-1)!.header.correlationId));
  assert.equal(await unavailable,'unavailable');assert.equal(row().content,'offline edit');
  h.sdk.config.ackTimeoutMs=10;
  const timeout=h.sdk.refreshMessageContent(conversation,reactionMessage);
  const timedOut=sent.at(-1)!.header.correlationId;await assert.rejects(timeout,/timed out/);
  receive.call(h.sdk,selectedContentFrame(timedOut,'late',24n));assert.equal(row().content,'offline edit');
  const deletion=h.sdk.refreshMessageContent(conversation,reactionMessage);
  receive.call(h.sdk,selectedContentFrame(sent.at(-1)!.header.correlationId,null,25n,'alice','owner'));
  assert.equal(await deletion,'applied');assert.equal(row().deleted,true);assert.equal(row().seqNumber,10n);
  assert.deepEqual(row().reactions,{});assert.equal(mutations,2);
  const resurrection=h.sdk.refreshMessageContent(conversation,reactionMessage);
  receive.call(h.sdk,selectedContentFrame(sent.at(-1)!.header.correlationId,'resurrected',26n));
  await assert.rejects(resurrection);assert.equal(row().deleted,true);
  const switching=h.sdk.refreshMessageContent(conversation,reactionMessage);
  const oldCid=sent.at(-1)!.header.correlationId;const rejected=assert.rejects(switching,/scope changed/);
  h.setUser('bob');await h.sdk.login('bob','synthetic');await rejected;
  receive.call(h.sdk,selectedContentFrame(oldCid,null,25n,'alice','owner'));
  assert.equal(h.sdk.storage.getMessages(conversation).length,0);
  assert.ok(sent.every(frame=>frame.header.type===FrameType.CONTENT_SNAPSHOT_REQUEST));
});

test('same-account reconnect requests bounded known parent content after authentication',async()=>{
  installStorage();
  const h=harness('alice');
  await h.sdk.login('alice','synthetic');
  h.sdk.storage.saveConversation({conversationId:conversation,title:'known',type:'GROUP' as any,createdAt:0,lastSeq:10n,unreadCount:0});
  reactionParent(h.sdk.storage);
  const sent:Frame[]=[];
  Object.assign(h.transport,{send(frame:Frame){sent.push(frame);return true;}});
  const previousSend=h.sdk.send.bind(h.sdk);
  Object.assign(h.sdk,{send(frame:Frame,cid:bigint){
    if(frame.header.type===FrameType.HANDSHAKE){
      const b=new Uint8Array(42),v=new DataView(b.buffer);v.setUint16(20,16,false);v.setUint32(38,0x400,false);
      return Promise.resolve(Frame.create(FrameType.HANDSHAKE_ACK,cid,b));
    }
    return previousSend(frame,cid);
  }});
  const state=(h.sdk as unknown as {handleStateChange(s:string):void}).handleStateChange;
  h.transport.open=false;state.call(h.sdk,'CLOSED');
  h.transport.open=true;state.call(h.sdk,'OPEN');
  for(let i=0;i<5;i++)await tick();
  assert.equal(h.sdk.isSessionAuthenticated,true);
  const queries=sent.filter(f=>f.header.type===FrameType.CONTENT_SNAPSHOT_REQUEST);
  assert.equal(queries.length,1);
  const receive=(h.sdk as unknown as {handleIncomingFrame(f:Frame):void}).handleIncomingFrame;
  receive.call(h.sdk,selectedContentFrame(queries[0].header.correlationId,'updated offline'));
  await tick();
  assert.equal(h.sdk.storage.getMessages(conversation)[0].content,'updated offline');
  assert.equal(h.sdk.storage.getAllConversations()[0].lastSeq,10n);
  assert.ok(!sent.some(f=>f.header.type===FrameType.ACKNOWLEDGE));
});


test('negotiated fresh replay installs content version in the send before ACK', async()=>{
  installStorage();
  const h=harness('alice');
  await h.sdk.login('alice','synthetic');
  const sent:Frame[]=[];
  Object.assign(h.transport,{send(frame:Frame){sent.push(frame);return true;}});
  const handshake=(h.sdk as unknown as {sendHandshake():void}).sendHandshake;
  const grant=async(cap:number)=>{
    h.setReply(async f=>{
      const bytes=new Uint8Array(42),v=new DataView(bytes.buffer);
      v.setUint16(20,16,false);v.setUint32(38,cap,false);
      if(cap&0x800)assert.equal(new DataView(f.payload.buffer,f.payload.byteOffset,f.payload.byteLength)
        .getUint32(f.payload.length-4,false)&0x800,0x800);
      return Frame.create(FrameType.HANDSHAKE_ACK,f.header.correlationId,bytes);
    });
    handshake.call(h.sdk);await tick();
  };
  const receive=(h.sdk as unknown as {handleIncomingFrame(f:Frame):void}).handleIncomingFrame;
  const ext=(text:string|null,version=20n,parent=reactionMessage,actor='alice',sendSeq=10n)=>
    selectedContentFrame(0n,text,version,'alice',actor,parent,sendSeq).payload;
  const frame=(text:string,addition:Uint8Array)=>deliveredEvent(reactionMessage,'original',text,10n,undefined,false,addition);
  const rows=()=>h.sdk.storage.getMessages(conversation);
  const acks=()=>sent.filter(x=>x.header.type===FrameType.ACKNOWLEDGE);
  await grant(0x400);
  receive.call(h.sdk,frame('Edited',ext('Edited')));
  assert.equal(rows().length,0);assert.equal(acks().length,0);
  await grant(0xC00);
  for(const bad of [frame('wrong',ext('Edited')),frame('Edited',ext('Edited',20n,'ffffffff-ffff-4fff-8fff-ffffffffffff')),
    frame('Edited',ext('Edited',20n,reactionMessage,'bob'))]){
    receive.call(h.sdk,bad);assert.equal(rows().length,0);assert.equal(acks().length,0);
  }
  receive.call(h.sdk,frame('Edited',ext('Edited')));
  assert.equal(rows()[0].content,'Edited');assert.equal(rows()[0].mutationSeq,20n);
  assert.equal(rows()[0].edited,true);assert.equal(rows()[0].seqNumber,10n);
  assert.equal(new DataView(acks()[0].payload.buffer,acks()[0].payload.byteOffset).getBigInt64(17,false),10n);
  receive.call(h.sdk,mutationFrame(25n,'Newer'));
  receive.call(h.sdk,frame('Edited',ext('Edited')));
  assert.equal(rows()[0].content,'Newer');assert.equal(rows()[0].mutationSeq,25n);
  const other='00000000-0000-4000-8000-000000000099';
  receive.call(h.sdk,deliveredEvent(other,'deleted-original','[Message deleted]',11n,undefined,false,
    ext(null,30n,other,'moderator',11n)));
  const deleted=rows().find(row=>row.messageId===other)!;
  assert.equal(deleted.deleted,true);assert.equal(deleted.mutationSeq,30n);
  assert.equal(deleted.mutationSender,'moderator');
});
