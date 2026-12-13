import test from 'node:test';
import assert from 'node:assert';
import { Frame, FrameDecoder, FrameEncoder, MAGIC } from '../src/protocol/frame.js';
import { FrameType } from '../src/protocol/types.js';
import { encodeHandshake } from '../src/protocol/payloads.js';

test('Frame encode and decode roundtrip', () => {
  const payload = new TextEncoder().encode('Hello Vibe Binary Protocol!');
  const frame = Frame.create(FrameType.COMMAND, 1001n, payload);

  assert.strictEqual(frame.header.magic, MAGIC);
  assert.strictEqual(frame.header.type, FrameType.COMMAND);
  assert.strictEqual(frame.header.correlationId, 1001n);
  assert.strictEqual(frame.header.payloadLength, payload.length);
  assert.strictEqual(frame.verifyChecksum(), true);

  const encoded = FrameEncoder.encode(frame);
  assert.strictEqual(encoded.length, 24 + payload.length);

  const decoder = new FrameDecoder();
  decoder.append(encoded);
  const decoded = decoder.nextFrame();

  assert.notStrictEqual(decoded, null);
  assert.strictEqual(decoded!.header.type, FrameType.COMMAND);
  assert.strictEqual(decoded!.header.correlationId, 1001n);
  assert.strictEqual(decoded!.header.payloadLength, payload.length);
  assert.strictEqual(new TextDecoder().decode(decoded!.payload), 'Hello Vibe Binary Protocol!');
});

test('Incremental chunk decoding handles split packets', () => {
  const payload = new TextEncoder().encode('Streaming across TCP packet boundaries');
  const frame = Frame.create(FrameType.CONVERSATION_EVENT, 42n, payload);
  const encoded = FrameEncoder.encode(frame);

  const decoder = new FrameDecoder();

  // Feed 10 bytes at a time
  let decoded: Frame | null = null;
  for (let i = 0; i < encoded.length; i += 10) {
    const chunk = encoded.slice(i, Math.min(i + 10, encoded.length));
    decoder.append(chunk);
    const f = decoder.nextFrame();
    if (f) {
      decoded = f;
    }
  }

  assert.notStrictEqual(decoded, null);
  assert.strictEqual(decoded!.header.correlationId, 42n);
  assert.strictEqual(new TextDecoder().decode(decoded!.payload), 'Streaming across TCP packet boundaries');
});

// Captured with the Java FrameEncoder and the v1 Handshake/HandshakeAck codecs.
// The fixtures represent ordinary, valid protocol traffic.
const javaHello = '564942450101000000000000000000110000001a322b75ad0000000100086e6f64652d73646b00066465736b2d3100000000';
const javaAck = '564942450102000000000000000000110000001a9ab872ae0000000100003a98010000000000019077fd3000000401020304';
const javaHeartbeat = '56494245010c0000000000000000001200000000cfbe26e1';

test('client hello matches a valid Java v1 handshake on the wire', () => {
  const fields = { clientVersionNumber: 1, clientVersionString: 'node-sdk', deviceId: 'desk-1', flags: 0 };
  const payload = encodeHandshake(fields);
  assert.equal(Buffer.from(payload).toString('hex'), javaHello.slice(48));
  assert.equal(Buffer.from(FrameEncoder.encode(Frame.create(FrameType.HANDSHAKE, 17n, payload)))
    .toString('hex'), javaHello);
});

test('decoder accepts a real Java handshake acknowledgement', () => {
  const decoder = new FrameDecoder();
  const wire = Buffer.from(javaAck, 'hex');
  decoder.append(wire.subarray(0, 13));
  assert.equal(decoder.nextFrame(), null);
  decoder.append(wire.subarray(13));
  const ack = decoder.nextFrame();
  assert.equal(ack?.header.type, FrameType.HANDSHAKE_ACK);
  assert.equal(ack.header.correlationId, 17n);
  assert.equal(Buffer.from(ack.payload).toString('hex'), javaAck.slice(48));
});

test('an empty heartbeat has a Java-compatible header checksum', () => {
  const heartbeat = Frame.create(FrameType.HEARTBEAT, 18n);
  assert.equal(Buffer.from(FrameEncoder.encode(heartbeat)).toString('hex'), javaHeartbeat);
});
