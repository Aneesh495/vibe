import { ErrorCode, CommandType } from './types.js';

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder();

export class BufferUtil {
  public static writeString(view: DataView, offset: number, str: string): number {
    const bytes = textEncoder.encode(str);
    view.setUint16(offset, bytes.length, false);
    offset += 2;
    new Uint8Array(view.buffer, view.byteOffset + offset, bytes.length).set(bytes);
    return offset + bytes.length;
  }

  public static readString(view: DataView, offset: number): { value: string; nextOffset: number } {
    const len = view.getUint16(offset, false);
    offset += 2;
    const bytes = new Uint8Array(view.buffer, view.byteOffset + offset, len);
    const value = textDecoder.decode(bytes);
    return { value, nextOffset: offset + len };
  }

  public static stringByteLength(str: string): number {
    return 2 + textEncoder.encode(str).length;
  }

  public static writeUUID(view: DataView, offset: number, uuidStr: string): number {
    const clean = uuidStr.replace(/-/g, '');
    const msb = BigInt('0x' + clean.slice(0, 16));
    const lsb = BigInt('0x' + clean.slice(16, 32));
    view.setBigInt64(offset, msb, false);
    view.setBigInt64(offset + 8, lsb, false);
    return offset + 16;
  }

  public static readUUID(view: DataView, offset: number): { value: string; nextOffset: number } {
    const msb = view.getBigInt64(offset, false);
    const lsb = view.getBigInt64(offset + 8, false);
    const hexMsb = (msb < 0n ? msb + 0x10000000000000000n : msb).toString(16).padStart(16, '0');
    const hexLsb = (lsb < 0n ? lsb + 0x10000000000000000n : lsb).toString(16).padStart(16, '0');
    const raw = hexMsb + hexLsb;
    const value = `${raw.slice(0, 8)}-${raw.slice(8, 12)}-${raw.slice(12, 16)}-${raw.slice(16, 20)}-${raw.slice(20, 32)}`;
    return { value, nextOffset: offset + 16 };
  }

  public static writeBytes(view: DataView, offset: number, bytes: Uint8Array): number {
    view.setUint32(offset, bytes.length, false);
    offset += 4;
    new Uint8Array(view.buffer, view.byteOffset + offset, bytes.length).set(bytes);
    return offset + bytes.length;
  }

  public static readBytes(view: DataView, offset: number): { value: Uint8Array; nextOffset: number } {
    const len = view.getUint32(offset, false);
    offset += 4;
    const slice = new Uint8Array(view.buffer, view.byteOffset + offset, len);
    const copy = new Uint8Array(slice);
    return { value: copy, nextOffset: offset + len };
  }

  public static bytesLength(bytes: Uint8Array): number {
    return 4 + bytes.length;
  }
}

// 0x01 HANDSHAKE
export interface HandshakePayload {
  clientVersionNumber: number;
  clientVersionString: string;
  deviceId: string;
  flags: number;
}

export function encodeHandshake(h: HandshakePayload): Uint8Array {
  const size = 4 + BufferUtil.stringByteLength(h.clientVersionString) + BufferUtil.stringByteLength(h.deviceId) + 4;
  const buf = new ArrayBuffer(size);
  const view = new DataView(buf);
  let offset = 0;
  view.setUint32(offset, h.clientVersionNumber, false);
  offset += 4;
  offset = BufferUtil.writeString(view, offset, h.clientVersionString);
  offset = BufferUtil.writeString(view, offset, h.deviceId);
  view.setUint32(offset, h.flags, false);
  return new Uint8Array(buf);
}

// Optional suffix on an ACK, only emitted for a requested capability.
export const CAP_SELECTED_REACTION_SNAPSHOT = 0x100;
export const CAP_SELECTED_REACTION_RECEIPT = 0x200;
export const CAP_SELECTED_CONTENT_SNAPSHOT = 0x400;
export const CAP_REPLAY_CONTENT = 0x800;
export function handshakeGrantedCapabilities(bytes: Uint8Array): number {
  if (bytes.byteLength < 22) return 0;
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const at = 22 + view.getUint16(20, false);
  return bytes.byteLength === at + 4 ? view.getUint32(at, false) : 0;
}

// 0x03 AUTHENTICATE
export interface AuthenticatePayload {
  authMethod: number; // 0x01: password, 0x02: token
  username: string;
  credential: string;
  deviceId: string;
}

export function encodeAuthenticate(a: AuthenticatePayload): Uint8Array {
  const size = 1 + BufferUtil.stringByteLength(a.username) + BufferUtil.stringByteLength(a.credential) + BufferUtil.stringByteLength(a.deviceId);
  const buf = new ArrayBuffer(size);
  const view = new DataView(buf);
  let offset = 0;
  view.setUint8(offset++, a.authMethod);
  offset = BufferUtil.writeString(view, offset, a.username);
  offset = BufferUtil.writeString(view, offset, a.credential);
  offset = BufferUtil.writeString(view, offset, a.deviceId);
  return new Uint8Array(buf);
}

// 0x04 AUTH_RESULT
export interface AuthResultPayload {
  status: number;
  userId: string;
  token: string;
  tokenExpiresAt: bigint;
  errorCode: number;
  errorMessage: string;
}

export function decodeAuthResult(bytes: Uint8Array): AuthResultPayload {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  let offset = 0;
  const status = view.getUint8(offset++);
  const { value: userId, nextOffset: o1 } = BufferUtil.readString(view, offset);
  const { value: token, nextOffset: o2 } = BufferUtil.readString(view, o1);
  const tokenExpiresAt = view.getBigInt64(o2, false);
  const errorCode = view.getUint16(o2 + 8, false);
  const { value: errorMessage } = BufferUtil.readString(view, o2 + 10);
  return { status, userId, token, tokenExpiresAt, errorCode, errorMessage };
}

// 0x06 COMMAND
export interface CommandPayload {
  commandType: CommandType;
  clientMessageId: string;
  conversationId: string | null;
  body: Uint8Array;
}

const ZERO_CONVERSATION_ID = '00000000-0000-0000-0000-000000000000';

export function encodeCommand(c: CommandPayload): Uint8Array {
  const size = 2 + BufferUtil.stringByteLength(c.clientMessageId) + 16 + BufferUtil.bytesLength(c.body);
  const buf = new ArrayBuffer(size);
  const view = new DataView(buf);
  view.setUint16(0, c.commandType, false);
  let offset = BufferUtil.writeString(view, 2, c.clientMessageId);
  offset = BufferUtil.writeUUID(view, offset, c.conversationId ?? ZERO_CONVERSATION_ID);
  BufferUtil.writeBytes(view, offset, c.body);
  return new Uint8Array(buf);
}

// 0x07 COMMAND_RESULT
export interface CommandResultPayload {
  status: number;
  assignedSeq: bigint;
  committedTimestamp: bigint;
  errorCode: number;
  payload: Uint8Array;
}

export function decodeCommandResult(bytes: Uint8Array): CommandResultPayload {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  let offset = 0;
  const status = view.getUint8(offset++);
  const assignedSeq = view.getBigInt64(offset, false);
  offset += 8;
  const committedTimestamp = view.getBigInt64(offset, false);
  offset += 8;
  const errorCode = view.getUint16(offset, false);
  offset += 2;
  const { value: payload } = BufferUtil.readBytes(view, offset);
  return { status, assignedSeq, committedTimestamp, errorCode, payload };
}

// 0x08 SUBSCRIBE
export interface SubscribePayload {
  conversationId: string;
  lastKnownSeq: bigint;
  limit: number;
  reactionParents?: string[];
  snapshotOnly?: boolean;
}

export function encodeSubscribe(s: SubscribePayload): Uint8Array {
  const parents = s.reactionParents;
  if (parents && parents.length > 100) throw new Error('Too many reaction parents');
  if (s.snapshotOnly && (s.lastKnownSeq !== 0n || s.limit !== 0 || !parents?.length))
    throw new Error('Snapshot-only requests require parents and no replay');
  const buf = new ArrayBuffer(28 + (parents ? 2 + 16 * parents.length : 0));
  const view = new DataView(buf);
  let offset = BufferUtil.writeUUID(view, 0, s.conversationId);
  view.setBigInt64(offset, s.lastKnownSeq, false);
  offset += 8;
  view.setUint32(offset, s.limit, false); offset += 4;
  if (parents) {
    view.setUint16(offset, parents.length | (s.snapshotOnly ? 0x8000 : 0), false); offset += 2;
    for (const id of parents) offset = BufferUtil.writeUUID(view, offset, id);
  }
  return new Uint8Array(buf);
}

// 0x09 CONVERSATION_EVENT
export interface ConversationEventPayload {
  conversationId: string;
  seqNumber: bigint;
  eventId: string;
  eventType: number;
  senderUserId: string;
  timestamp: bigint;
  payload: Uint8Array;
}

export function decodeConversationEvent(bytes: Uint8Array): ConversationEventPayload {
  const view = new DataView(new Uint8Array(bytes).buffer);
  let offset = 0;
  const { value: conversationId, nextOffset: o1 } = BufferUtil.readUUID(view, offset);
  const seqNumber = view.getBigInt64(o1, false);
  offset = o1 + 8;
  const { value: eventId, nextOffset: o2 } = BufferUtil.readUUID(view, offset);
  const eventType = view.getUint16(o2, false);
  offset = o2 + 2;
  const { value: senderUserId, nextOffset: o3 } = BufferUtil.readString(view, offset);
  const timestamp = view.getBigInt64(o3, false);
  offset = o3 + 8;
  const { value: payload, nextOffset } = BufferUtil.readBytes(view, offset);
  if (nextOffset !== view.byteLength) throw new Error('Invalid conversation event length');
  return { conversationId, seqNumber, eventId, eventType, senderUserId, timestamp, payload };
}

// Java reaction bodies contain only a target UUID and a UTF-8 string.
export function decodeReactionBody(bytes: Uint8Array): {messageId: string; emoji: string} {
  const view = new DataView(new Uint8Array(bytes).buffer);
  const messageId = BufferUtil.readUUID(view, 0).value;
  const length = view.getUint16(16, false);
  if (!length || length + 18 !== view.byteLength) throw new Error('Invalid reaction body length');
  const emoji = new TextDecoder('utf-8', {fatal: true, ignoreBOM: true})
    .decode(new Uint8Array(view.buffer, 18, length));
  return {messageId, emoji};
}

/** A complete reaction set at the envelope's conversation watermark. */
export function decodeReactionSnapshotBody(bytes: Uint8Array): {
  messageId: string; complete: boolean; actors: [string,string][];
} {
  if (bytes.length < 19 || bytes.length > 65536) throw new Error('Invalid reaction snapshot size');
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const messageId = BufferUtil.readUUID(view, 0).value;
  const status = view.getUint8(16);
  const count = view.getUint16(17, false);
  if (count > 256 || status > 1 || (status === 1 && count !== 0))
    throw new Error('Invalid reaction snapshot header');
  let at = 19;
  const utf8 = new TextDecoder('utf-8', {fatal: true, ignoreBOM: true});
  const read = () => {
    const len = view.getUint16(at, false); at += 2;
    if (!len || at + len > bytes.length) throw new Error('Invalid reaction snapshot string');
    const value = utf8.decode(bytes.subarray(at, at + len)); at += len;
    return value;
  };
  const actors: [string,string][] = [];
  const keys = new Set<string>();
  for (let i = 0; i < count; i++) {
    const emoji = read(), userId = read();
    const key = JSON.stringify([emoji,userId]);
    if (keys.has(key)) throw new Error('Duplicate reaction actor');
    keys.add(key);
    actors.push([emoji,userId]);
  }
  if (at !== bytes.length) throw new Error('Trailing reaction snapshot bytes');
  return {messageId, complete: status === 0, actors};
}

// Inner edit body is target UUID plus a bounded UTF-8 string; deletion
// carries only the target UUID. Reject trailing bytes and invalid encoding.
export function decodeMessageMutationBody(bytes: Uint8Array, deleted: boolean): {messageId: string; content: string | null} {
  const view=new DataView(bytes.buffer,bytes.byteOffset,bytes.byteLength);
  if (bytes.byteLength<16) throw new Error('Invalid mutation target');
  const messageId=BufferUtil.readUUID(view,0).value;
  if (deleted) {
    if (bytes.byteLength!==16) throw new Error('Invalid deletion body length');
    return {messageId,content:null};
  }
  if (bytes.byteLength<18) throw new Error('Invalid edit body length');
  const length=view.getUint16(16,false);
  if (bytes.byteLength!==18+length) throw new Error('Invalid edit body length');
  const content=new TextDecoder('utf-8',{fatal:true,ignoreBOM:true}).decode(bytes.subarray(18));
  return {messageId,content};
}

// Inner MESSAGE_SENT event body, matching the Java domain event codec.
export interface MessageSentBody {
  messageId: string;
  clientMessageId: string;
  content: string;
  replyToMessageId?: string;
  replayContent?: ContentSnapshotPayload;
}

export function decodeMessageSentBody(bytes: Uint8Array, allowReplayContent = false): MessageSentBody {
  // Copy into a bounded buffer; length reads cannot escape this event.
  const view = new DataView(new Uint8Array(bytes).buffer);
  const message = BufferUtil.readUUID(view, 0);
  const client = BufferUtil.readString(view, message.nextOffset);
  const content = BufferUtil.readString(view, client.nextOffset);
  let at = content.nextOffset;
  const attachment = view.getUint8(at++);
  if (attachment === 1) {
    const id = BufferUtil.readUUID(view, at);
    const name = BufferUtil.readString(view, id.nextOffset);
    const mime = BufferUtil.readString(view, name.nextOffset);
    at = mime.nextOffset;
    const size = view.getBigInt64(at, false);
    view.getUint32(at + 8, false);
    const completed = view.getUint8(at + 12);
    if (size < 0n || (completed !== 0 && completed !== 1)) throw new Error('Invalid attachment metadata');
    at += 13;
  } else if (attachment !== 0) throw new Error('Invalid attachment flag');
  // Older Java events omitted the final reply flag; the attachment flag
  // is always present. Current events must contain the complete UUID.
  if (at === view.byteLength) {
    return {messageId: message.value, clientMessageId: client.value, content: content.value};
  }
  const reply = view.getUint8(at++);
  if ((reply !== 0 && reply !== 1) || at + (reply === 1 ? 16 : 0) > view.byteLength) {
    throw new Error('Invalid reply flag or length');
  }
  const replyTo = reply === 1 ? BufferUtil.readUUID(view, at).value : undefined;
  at += reply === 1 ? 16 : 0;
  if (at !== view.byteLength && !allowReplayContent) throw new Error('Unexpected replay metadata');
  const replayContent = at === view.byteLength ? undefined :
    decodeContentSnapshot(new Uint8Array(view.buffer, at));
  return {messageId: message.value, clientMessageId: client.value, content: content.value,
    ...(replyTo === undefined ? {} : {replyToMessageId: replyTo}),
    ...(replayContent === undefined ? {} : {replayContent})};
}

// 0x0A ACKNOWLEDGE
export interface AcknowledgePayload {
  conversationId: string;
  ackType: number; // 0x01: delivered, 0x02: read
  upToSeq: bigint;
  ackTimestamp: bigint;
}

export function encodeAcknowledge(a: AcknowledgePayload): Uint8Array {
  const buf = new ArrayBuffer(16 + 1 + 8 + 8);
  const view = new DataView(buf);
  let offset = BufferUtil.writeUUID(view, 0, a.conversationId);
  view.setUint8(offset++, a.ackType);
  view.setBigInt64(offset, a.upToSeq, false);
  offset += 8;
  view.setBigInt64(offset, a.ackTimestamp, false);
  return new Uint8Array(buf);
}

// 0x0C HEARTBEAT
export function encodeHeartbeat(timestamp: bigint, isPing = true): Uint8Array {
  const buf = new ArrayBuffer(8 + 1);
  const view = new DataView(buf);
  view.setBigInt64(0, timestamp, false);
  view.setUint8(8, isPing ? 1 : 0);
  return new Uint8Array(buf);
}

// 0x0F ERROR
export interface ErrorPayload {
  errorCode: ErrorCode;
  message: string;
  details: Uint8Array;
}

export function decodeError(bytes: Uint8Array): ErrorPayload {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const errorCode = view.getUint16(0, false) as ErrorCode;
  const { value: message, nextOffset } = BufferUtil.readString(view, 2);
  const { value: details } = BufferUtil.readBytes(view, nextOffset);
  return { errorCode, message, details };
}


// 0x10: exactly two UUIDs, with no delivery or replay cursor.
export function encodeContentSnapshotRequest(conversationId: string, messageId: string): Uint8Array {
  const uuid=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
  if (!uuid.test(conversationId) || !uuid.test(messageId)) throw new Error('Invalid content snapshot identity');
  const view=new DataView(new ArrayBuffer(32));
  BufferUtil.writeUUID(view,0,conversationId);
  BufferUtil.writeUUID(view,16,messageId);
  return new Uint8Array(view.buffer);
}

export interface ContentSnapshotPayload {
  conversationId:string; messageId:string; sendSeq:bigint; mutationSeq:bigint; watermark:bigint;
  editedAt:bigint; senderUserId:string; mutationActorUserId:string;
  replyToMessageId?:string; deleted:boolean; content:string;
}

// 0x11: exact Java signed-long/short UTF-8 encoding; bound every read to
// the frame slice and reject trailing bytes, malformed flags and text.
export function decodeContentSnapshot(bytes:Uint8Array):ContentSnapshotPayload {
  if (bytes.length<72 || bytes.length>65536) throw new Error('Invalid content snapshot size');
  const view=new DataView(bytes.buffer,bytes.byteOffset,bytes.byteLength);
  const conversationId=BufferUtil.readUUID(view,0).value, messageId=BufferUtil.readUUID(view,16).value;
  const sendSeq=view.getBigInt64(32,false), mutationSeq=view.getBigInt64(40,false);
  const watermark=view.getBigInt64(48,false), editedAt=view.getBigInt64(56,false);
  let at=64;
  const utf8=new TextDecoder('utf-8',{fatal:true,ignoreBOM:true});
  const text=()=>{
    if(at+2>bytes.length)throw new Error('Truncated content snapshot text');
    const length=view.getUint16(at,false); at+=2;
    if(at+length>bytes.length)throw new Error('Truncated content snapshot text');
    const value=utf8.decode(bytes.subarray(at,at+length)); at+=length;
    return value;
  };
  const flag=()=>{
    if(at>=bytes.length)throw new Error('Truncated content snapshot flag');
    const value=view.getUint8(at++);
    if(value>1)throw new Error('Invalid content snapshot flag');
    return value===1;
  };
  const senderUserId=text(), mutationActorUserId=text();
  let replyToMessageId:string|undefined;
  if(flag()){
    if(at+16>bytes.length)throw new Error('Truncated content snapshot reply');
    replyToMessageId=BufferUtil.readUUID(view,at).value; at+=16;
  }
  const deleted=flag(), content=text();
  // Java String.isBlank uses Character.isWhitespace, not JS trim().
  const blank=/^[\u0009-\u000d\u001c-\u0020\u1680\u2000-\u2006\u2008-\u200a\u2028\u2029\u205f\u3000]*$/u;
  if(at!==bytes.length || sendSeq<=0n || mutationSeq<=sendSeq || watermark<mutationSeq ||
      blank.test(senderUserId) || blank.test(mutationActorUserId) || (deleted&&content!==''))
    throw new Error('Invalid content snapshot identity or length');
  return {conversationId,messageId,sendSeq,mutationSeq,watermark,editedAt,senderUserId,
    mutationActorUserId,...(replyToMessageId===undefined?{}:{replyToMessageId}),deleted,content};
}
