import assert from 'node:assert/strict';
import test from 'node:test';
import bcrypt from 'bcryptjs';
import { VibeClient } from '../src/client/client.js';
import { Frame } from '../src/protocol/frame.js';
import { encodeCreateConversationCommand } from '../src/protocol/commands.js';
import { BufferUtil } from '../src/protocol/payloads.js';
import { CommandType, ConversationType, FrameType } from '../src/protocol/types.js';

const client = () => new VibeClient({ wsUrl: 'ws://127.0.0.1:1/ws', deviceId: 'registration-test' });
const auth = {
  status: 0, userId: 'u-test', token: 'synthetic', tokenExpiresAt: 0n, errorCode: 0, errorMessage: '',
};

function registrationHash(payload: Uint8Array): string {
  const frame = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  assert.equal(frame.getUint16(0, false), CommandType.REGISTER_USER);
  const afterId = BufferUtil.readString(frame, 2).nextOffset;
  const bytes = BufferUtil.readBytes(frame, afterId + 16).value;
  const body = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  assert.equal(body.getUint16(0, false), CommandType.REGISTER_USER);
  let offset = 2 + 16 + 8;
  for (let field = 0; field < 4; field++) offset = BufferUtil.readString(body, offset).nextOffset;
  return BufferUtil.readString(body, offset).value;
}

test('registration sends a salted Java-compatible bcrypt hash and logs in with the original password', async () => {
  const sdk = client();
  const password = 'synthetic-étude-🍋';
  const hashes: string[] = [];
  const logins: Array<[string, string]> = [];
  Object.assign(sdk, {
    async send(frame: Frame) {
      assert.equal(frame.header.type, FrameType.COMMAND);
      hashes.push(registrationHash(frame.payload));
      return Frame.create(FrameType.COMMAND_RESULT, frame.header.correlationId,
        new Uint8Array(1 + 8 + 8 + 2 + 4));
    },
    async login(user: string, credential: string) {
      logins.push([user, credential]);
      return auth;
    },
  });
  assert.deepEqual(await sdk.register('local-1', password, 'Local'), auth);
  assert.deepEqual(await sdk.register('local-2', password, 'Local'), auth);
  assert.deepEqual(logins, [['local-1', password], ['local-2', password]]);
  for (const hash of hashes) {
    assert.match(hash, /^\$2a\$10\$/);
    assert.equal(await bcrypt.compare(password, hash), true);
    assert.equal(await bcrypt.compare('wrong-synthetic-pass', hash), false);
  }
  assert.notEqual(hashes[0], hashes[1]);
});

test('rejects a password over bcrypt’s UTF-8 byte limit before opening a request', async () => {
  const sdk = client();
  let called = false;
  Object.assign(sdk, {
    async send() {
      called = true;
      throw new Error('unexpected request');
    },
  });
  await assert.rejects(sdk.register('local', 'é'.repeat(37), 'Local'), /72 UTF-8 bytes/);
  assert.equal(called, false);
});

test('direct and group creation match the Java command bytes', () => {
  const prefix = '002000000000000040008000000000000001000000000000000700056f776e657200056465762d610006746573742d3100000000000040008000000000000002';
  const suffix = '000954657374205465616d000200056f776e6572000470656572';
  for (const [convType, ordinal] of [[ConversationType.DIRECT, '00'], [ConversationType.GROUP, '01']] as const) {
    const bytes = encodeCreateConversationCommand({
      commandId: '00000000-0000-4000-8000-000000000001', timestamp: 7n,
      callerUserId: 'owner', callerDeviceId: 'dev-a', clientMessageId: 'test-1',
      conversationId: '00000000-0000-4000-8000-000000000002', convType,
      title: 'Test Team', memberUserIds: ['owner', 'peer'],
    });
    assert.equal(Buffer.from(bytes).toString('hex'), prefix + ordinal + suffix, convType);
  }
});
