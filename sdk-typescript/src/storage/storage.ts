import { CommandType, ConversationType, MessageDeliveryStatus } from '../protocol/types.js';
import { BufferUtil } from '../protocol/payloads.js';

export interface StoredConversation {
  conversationId: string;
  type: ConversationType;
  title: string;
  createdAt: number;
  lastSeq: bigint;
  unreadCount: number;
}

export interface StoredMessage {
  messageId: string;
  conversationId: string;
  senderId: string;
  seqNumber: bigint;
  content: string;
  timestamp: number;
  status: MessageDeliveryStatus;
  attachmentId?: string;
  attachmentName?: string;
  attachmentSize?: number;
  replyToMessageId?: string;
  reactions?: Record<string, string[]>;
  reactionsUnavailable?: boolean;
  mutationSeq?: bigint;
  mutationSender?: string;
  edited?: boolean;
  deleted?: boolean;
}

export interface OutboxItem {
  clientMessageId: string;
  commandType: CommandType;
  conversationId: string | null;
  payload: Uint8Array;
  createdAt: number;
  retryCount: number;
}

const MAX_OUTBOX_ITEMS = 128;
const MAX_PAYLOAD_BYTES = 128 * 1024;
const MAX_OUTBOX_JSON = 2_000_000;

export interface QueuedSend {
  callerUserId: string;
  messageId: string;
  conversationId: string;
  content: string;
  replyToMessageId?: string;
}

// Validate the exact supported SEND_MESSAGE envelope and body before replay.
// A persisted object cannot select another command, caller or conversation.
export function decodeQueuedSend(item: OutboxItem, ownerId?: string): QueuedSend {
  if (item.commandType !== CommandType.SEND_MESSAGE || !item.conversationId ||
      item.payload.length > MAX_PAYLOAD_BYTES) throw new Error('Invalid queued command');
  const envelope = new Uint8Array(item.payload);
  const v = new DataView(envelope.buffer);
  if (v.getUint16(0, false) !== CommandType.SEND_MESSAGE) throw new Error('Invalid envelope type');
  const outerId = BufferUtil.readString(v, 2);
  const conv = BufferUtil.readUUID(v, outerId.nextOffset);
  const body = BufferUtil.readBytes(v, conv.nextOffset);
  if (body.nextOffset !== envelope.length || outerId.value !== item.clientMessageId ||
      conv.value !== item.conversationId.toLowerCase()) throw new Error('Queued envelope mismatch');
  const bv = new DataView(body.value.buffer);
  if (bv.getUint16(0, false) !== CommandType.SEND_MESSAGE) throw new Error('Invalid queued body type');
  const caller = BufferUtil.readString(bv, 26);
  const device = BufferUtil.readString(bv, caller.nextOffset);
  const innerId = BufferUtil.readString(bv, device.nextOffset);
  const msg = BufferUtil.readUUID(bv, innerId.nextOffset);
  const innerConv = BufferUtil.readUUID(bv, msg.nextOffset);
  const content = BufferUtil.readString(bv, innerConv.nextOffset);
  if (!caller.value || (ownerId !== undefined && caller.value !== ownerId) ||
      innerId.value !== item.clientMessageId || innerConv.value !== conv.value ||
      content.nextOffset + 2 > body.value.length ||
      bv.getUint8(content.nextOffset) !== 0) {
    throw new Error('Queued body mismatch');
  }
  const flag = bv.getUint8(content.nextOffset + 1);
  const end = content.nextOffset + 2;
  if ((flag !== 0 && flag !== 1) || end + (flag === 1 ? 16 : 0) !== body.value.length) {
    throw new Error('Invalid queued reply identifier');
  }
  const reply = flag === 1 ? BufferUtil.readUUID(bv, end).value : undefined;
  return { callerUserId: caller.value, messageId: msg.value, conversationId: conv.value, content: content.value,
    ...(reply === undefined ? {} : {replyToMessageId: reply}) };
}

// In Node (including SDK tests), independent instances share one JS realm.
// Browser contexts must use the browser's actual origin-scoped Web Locks.
const realmOutboxLocks = new Map<string, Promise<void>>();
async function withRealmLock<T>(name: string, operation: () => T | Promise<T>): Promise<T> {
  const before = realmOutboxLocks.get(name) ?? Promise.resolve();
  let unlock!: () => void;
  const gate = new Promise<void>(resolve => { unlock = resolve; });
  const tail = before.then(() => gate);
  realmOutboxLocks.set(name, tail);
  await before;
  try { return await operation(); }
  finally {
    unlock();
    if (realmOutboxLocks.get(name) === tail) realmOutboxLocks.delete(name);
  }
}

export class VibeClientStorage {
  // Version each user's individual reaction, including removal tombstones.
  // The map is scoped to this account's in-memory message cache.
  private reactionVersions = new Map<string, {seq: bigint; present: boolean}>();
  private reactionWatermarks = new Map<string, bigint>();
  private unavailableReactionWatermarks = new Map<string, bigint>();
  private conversations = new Map<string, StoredConversation>();
  private messages = new Map<string, StoredMessage[]>();
  private outbox: OutboxItem[] = [];
  private durable = false;
  private suppressOutboxPersistence = false;
  // Record identities known to exist in the last successful localStorage
  // image; a failed save must not erase that knowledge.
  private persistedIds = new Set<string>();

  // No implicit origin-wide storage. A caller must supply an owned namespace.
  constructor(private readonly storagePrefix: string | null = null, private readonly ownerId?: string) {
    this.loadConversations();
    this.loadOutbox();
  }

  public get outboxDurable(): boolean { return this.durable && this.sharedPersistenceAvailable; }
  public get pendingOutboxCount(): number { return this.outbox.length; }

  private get sharedPersistenceAvailable(): boolean {
    return this.storagePrefix !== null &&
      (typeof window === 'undefined' || typeof globalThis.navigator?.locks?.request === 'function');
  }

  // All cooperating browser SDKs use the same namespace-specific lock.
  // A browser without Web Locks must not write shared durable state. Node
  // instances use a realm-local mutex, not a cross-process durability claim.
  private async withOutboxLock<T>(kind: 'mutation' | 'drain',
      operation: (locked: boolean) => T | Promise<T>): Promise<T> {
    if (!this.sharedPersistenceAvailable) return operation(false);
    const name = `vibe:${this.storagePrefix}:outbox:${kind}`;
    const locks = globalThis.navigator?.locks;
    if (locks) {
      let entered = false;
      try {
        return await locks.request(name, () => { entered = true; return operation(true); });
      } catch (error) {
        if (entered) throw error;
        return operation(false);
      }
    }
    return withRealmLock(name, () => operation(true));
  }

  public async withSharedDrain<T>(operation: () => T | Promise<T>): Promise<T> {
    return this.withOutboxLock('drain', locked => {
      if (!locked && this.sharedPersistenceAvailable) throw new Error('Shared drain lock unavailable');
      return operation();
    });
  }

  private withPersistence<T>(allowed: boolean, operation: () => T): T {
    const before = this.suppressOutboxPersistence;
    this.suppressOutboxPersistence = before || !allowed;
    try { return operation(); }
    finally { this.suppressOutboxPersistence = before; }
  }

  // The lock protects read/modify/write of the whole legacy image. Keep
  // local-only items after a failed save; a stale persisted item removed by
  // another context must not be added back.
  private refreshOutbox(): boolean {
    const before = this.outbox;
    const persisted = this.persistedIds;
    const memoryOnly = before.filter(item => !persisted.has(item.clientMessageId));
    this.outbox = [];
    this.persistedIds = new Set();
    if (!this.loadOutbox()) {
      this.outbox = before;
      this.persistedIds = persisted;
      this.durable = false;
      return false;
    }
    for (const item of memoryOnly) {
      if (!this.outbox.some(current => current.clientMessageId === item.clientMessageId)) {
        this.outbox.push(item);
        this.durable = false;
      }
    }
    return true;
  }

  public async refreshSharedOutbox(): Promise<boolean> {
    return this.withOutboxLock('mutation', locked => {
      if (!locked) { this.durable=false; return false; }
      return this.refreshOutbox();
    });
  }

  /**
   * Retry persistence of the current queue only. Take the same mutation lock
   * and fresh snapshot as enqueue/settle; never write a stale durable image.
   * The exact command payloads and identities survive quota recovery.
   */
  public async retrySharedOutboxPersistence(): Promise<boolean> {
    return this.withOutboxLock('mutation', locked => {
      if (!locked || !this.refreshOutbox()) { this.durable=false; return false; }
      return this.saveOutbox();
    });
  }

  public async enqueueSharedOutbox(item: OutboxItem): Promise<boolean> {
    return this.withOutboxLock('mutation', locked => {
      const fresh = locked && this.refreshOutbox();
      return this.withPersistence(fresh, () => this.enqueueOutbox(item));
    });
  }

  public async nextSharedOutboxAttempt(): Promise<{item: OutboxItem | null; durable: boolean}> {
    return this.withOutboxLock('mutation', locked => {
      const fresh = locked && this.refreshOutbox();
      // A durable stale image cannot authorize another dispatch when the
      // shared snapshot cannot be read. Memory-only records remain usable.
      if (!fresh && this.persistedIds.size) return {item: null, durable: false};
      const item = this.getPendingOutbox()[0] ?? null;
      if (!item) return {item, durable: this.durable};
      const durable = this.withPersistence(fresh, () => this.noteOutboxAttempt(item.clientMessageId));
      return {item, durable};
    });
  }

  public async settleSharedOutbox(clientMessageId: string): Promise<{removed: boolean; durable: boolean}> {
    return this.withOutboxLock('mutation', locked => {
      const fresh = locked && this.refreshOutbox();
      return this.withPersistence(fresh, () => this.settleOutbox(clientMessageId));
    });
  }

  private loadConversations(): void {
    if (this.storagePrefix === null) return;
    try {
      if (typeof localStorage === 'undefined') return;
      const convs = localStorage.getItem(`${this.storagePrefix}conversations`);
      if (convs) {
        const parsed = JSON.parse(convs);
        if (Array.isArray(parsed)) for (const c of parsed) {
          this.conversations.set(c.conversationId, { ...c, lastSeq: BigInt(c.lastSeq) });
        }
      }
    } catch {
      // A damaged conversation cache is independent of queued commands.
      this.conversations.clear();
    }
  }

  private saveConversations(): void {
    if (this.storagePrefix === null) return;
    try {
      if (typeof localStorage === 'undefined') return;
      const convList = Array.from(this.conversations.values()).map(c => ({
        ...c, lastSeq: c.lastSeq.toString(),
      }));
      localStorage.setItem(`${this.storagePrefix}conversations`, JSON.stringify(convList));
    } catch { /* The conversation cache is optional. */ }
  }

  private loadOutbox(): boolean {
    if (!this.sharedPersistenceAvailable || this.storagePrefix === null) return false;
    try {
      if (typeof localStorage === 'undefined') return false;
      const raw = localStorage.getItem(`${this.storagePrefix}outbox-v1`);
      if (raw && raw.length > MAX_OUTBOX_JSON) return false;
      const parsed = raw ? JSON.parse(raw) : [];
      if (!Array.isArray(parsed)) return false;
      const seen = new Set<string>();
      let invalid = false;
      for (const record of parsed) {
        if (this.outbox.length >= MAX_OUTBOX_ITEMS) { invalid = true; break; }
        try {
          if (!record || !Array.isArray(record.payload) || record.payload.length > MAX_PAYLOAD_BYTES ||
              !record.payload.every((b: unknown) => typeof b === 'number' && Number.isInteger(b) && b >= 0 && b <= 255)) {
            invalid = true;
            continue;
          }
          const item: OutboxItem = {
            clientMessageId: record.clientMessageId, commandType: record.commandType,
            conversationId: record.conversationId, payload: new Uint8Array(record.payload),
            createdAt: record.createdAt, retryCount: record.retryCount,
          };
          const message = this.validate(item);
          if (seen.has(item.clientMessageId)) { invalid = true; continue; }
          seen.add(item.clientMessageId);
          this.outbox.push(item);
          this.persistedIds.add(item.clientMessageId);
          // A persisted command is the source of its optimistic message row.
          // Restore it only after envelope/account/identity validation, before
          // the authenticated storage is exposed to the browser.
          this.saveMessage({
            messageId: message.messageId,
            conversationId: message.conversationId,
            senderId: message.callerUserId,
            seqNumber: 0n,
            content: message.content,
            ...(message.replyToMessageId === undefined ? {} : {replyToMessageId: message.replyToMessageId}),
            timestamp: item.createdAt,
            status: MessageDeliveryStatus.PENDING_OUTBOX,
          });
        } catch { invalid = true; }
      }
      this.durable = !invalid;
      return true;
    } catch {
      this.durable = false;
      return false;
    }
  }

  private validate(item: OutboxItem): QueuedSend {
    if (typeof item.clientMessageId !== 'string' || !item.clientMessageId ||
        item.clientMessageId.length > 256 || typeof item.conversationId !== 'string' ||
        !Number.isSafeInteger(item.createdAt) || item.createdAt < 0 ||
        !Number.isSafeInteger(item.retryCount) || item.retryCount < 0 ||
        !(item.payload instanceof Uint8Array)) throw new Error('Invalid outbox record');
    return decodeQueuedSend(item, this.ownerId);
  }

  private saveOutbox(): boolean {
    this.durable = false;
    if (this.suppressOutboxPersistence || !this.sharedPersistenceAvailable ||
        this.storagePrefix === null || this.outbox.length > MAX_OUTBOX_ITEMS) return false;
    try {
      if (typeof localStorage === 'undefined') return false;
      const key = `${this.storagePrefix}outbox-v1`;
      if (!this.outbox.length) localStorage.removeItem(key);
      else {
        const raw = JSON.stringify(this.outbox.map(item => ({ ...item, payload: Array.from(item.payload) })));
        if (raw.length > MAX_OUTBOX_JSON) return false;
        localStorage.setItem(key, raw);
      }
      this.persistedIds = new Set(this.outbox.map(record => record.clientMessageId));
      this.durable = true;
    } catch { /* Keep the in-memory queue and report failure to the caller. */ }
    return this.durable;
  }

  public saveConversation(conv: StoredConversation): void {
    this.conversations.set(conv.conversationId, conv);
    this.saveConversations();
  }

  public getConversation(id: string): StoredConversation | undefined { return this.conversations.get(id); }

  public getAllConversations(): StoredConversation[] {
    return Array.from(this.conversations.values()).sort((a, b) => Number(b.lastSeq - a.lastSeq));
  }

  public saveMessage(msg: StoredMessage): void {
    const list = this.messages.get(msg.conversationId) || [];
    const idx = list.findIndex(m => m.messageId === msg.messageId);
    if (idx >= 0) {
      const existing = list[idx];
      // A command result may arrive after the delivery event for this message.
      // Preserve an authoritative delivered/read row against weaker local
      // acknowledgements, regardless of frame arrival order.
      if ((existing.status === MessageDeliveryStatus.DELIVERED ||
           existing.status === MessageDeliveryStatus.READ) &&
          (msg.status === MessageDeliveryStatus.PENDING_OUTBOX ||
           msg.status === MessageDeliveryStatus.COMMITTED)) return;
      if (existing.status === MessageDeliveryStatus.READ &&
          msg.status === MessageDeliveryStatus.DELIVERED) return;
      list[idx] = {...msg,
        ...(existing.mutationSeq !== undefined ? {mutationSeq: existing.mutationSeq,
          mutationSender: existing.mutationSender, edited: existing.edited,
          deleted: existing.deleted, content: existing.content} : {}),
        ...(msg.reactions === undefined && existing.reactions !== undefined ? {reactions: existing.reactions} : {}),
        ...(msg.reactionsUnavailable === undefined && existing.reactionsUnavailable !== undefined
          ? {reactionsUnavailable: existing.reactionsUnavailable} : {}),
        ...(existing.deleted ? {attachmentId:undefined,attachmentName:undefined,attachmentSize:undefined,
          reactions:{},reactionsUnavailable:false} : {})};
      if (existing.seqNumber !== msg.seqNumber) {
        list.sort((a, b) => a.seqNumber < b.seqNumber ? -1 : a.seqNumber > b.seqNumber ? 1 : 0);
      }
    }
    else {
      list.push(msg);
      list.sort((a, b) => a.seqNumber < b.seqNumber ? -1 : a.seqNumber > b.seqNumber ? 1 : 0);
    }
    this.messages.set(msg.conversationId, list);
  }


  // A mutation is not a new message or a new send identity. The live
  // envelope's sequence is independent of the immutable send sequence.
  public applyMessageMutation(conversationId: string, messageId: string, sender: string,
      seq: bigint, content: string | null): 'applied' | 'known' | 'rejected' {
    const list=this.messages.get(conversationId);
    const index=list?.findIndex(row=>row.messageId===messageId)??-1;
    if (!list || index<0 || !sender) return 'rejected';
    const row=list[index];
    const deleted=content===null;
    // The authenticated server authorizes owner deletions. An edit must
    // still name the original author; do not infer a moderator role locally.
    if (row.seqNumber<=0n || seq<=row.seqNumber || (!deleted&&sender!==row.senderId)) return 'rejected';
    const previous=row.mutationSeq;
    if (previous!==undefined && seq<previous) return deleted&&!row.deleted?'rejected':'known';
    if (previous===seq) {
      return !!row.deleted===deleted&&row.mutationSender===sender&&(deleted||row.content===content)
        ? 'known':'rejected';
    }
    if (row.deleted) return 'rejected';
    if (deleted) {
      const parentKey=JSON.stringify([conversationId,messageId]);
      const prefix=parentKey.slice(0,-1)+',';
      for (const key of this.reactionVersions.keys()) if (key.startsWith(prefix)) this.reactionVersions.delete(key);
      this.reactionWatermarks.delete(parentKey);
      this.unavailableReactionWatermarks.delete(parentKey);
      list[index]={...row,content:'[Message deleted]',deleted:true,edited:false,mutationSeq:seq,mutationSender:sender,
        attachmentId:undefined,attachmentName:undefined,attachmentSize:undefined,reactions:{},reactionsUnavailable:false};
    } else {
      list[index]={...row,content,edited:true,mutationSeq:seq,mutationSender:sender};
    }
    return 'applied';
  }

  public applyReaction(conversationId: string, messageId: string, emoji: string,
      userId: string, seq: bigint, present: boolean): boolean {
    const list = this.messages.get(conversationId);
    if (!list || !emoji || !userId) return false;
    const index = list.findIndex(m => m.messageId === messageId);
    if (index < 0) return false;
    const message = list[index];
    if (message.deleted || message.seqNumber <= 0n || seq <= message.seqNumber) return false;
    const watermark = this.reactionWatermarks.get(JSON.stringify([conversationId,messageId]));
    if (watermark !== undefined && seq <= watermark) return true;
    const key = JSON.stringify([conversationId, messageId, emoji, userId]);
    const previous = this.reactionVersions.get(key);
    if (previous && seq < previous.seq) return true; // known old event
    if (previous && seq === previous.seq) return previous.present === present;
    this.reactionVersions.set(key, {seq, present});
    // Map ownership prevents arbitrary emoji keys from accessing an object prototype.
    const reactions = new Map(Object.entries(message.reactions ?? {}));
    const users = new Set(reactions.get(emoji) ?? []);
    if (present) users.add(userId); else users.delete(userId);
    if (users.size) reactions.set(emoji, [...users]); else reactions.delete(emoji);
    list[index] = {...message, reactions: Object.fromEntries(reactions)};
    return true;
  }

  public applyReactionSnapshot(conversationId: string, messageId: string, watermark: bigint,
      actors: [string,string][]): boolean {
    const list = this.messages.get(conversationId);
    const index = list?.findIndex(m => m.messageId === messageId) ?? -1;
    if (!list || index < 0) return false;
    const message = list[index];
    const parentKey = JSON.stringify([conversationId,messageId]);
    const previousWatermark = this.reactionWatermarks.get(parentKey);
    const unavailable = this.unavailableReactionWatermarks.get(parentKey);
    if (message.deleted || message.seqNumber <= 0n || watermark < message.seqNumber ||
        (unavailable !== undefined && watermark < unavailable) ||
        (previousWatermark !== undefined && watermark <= previousWatermark)) return false;

    const current = new Map(Object.entries(message.reactions ?? {}).map(([e,u]) => [e,new Set(u)]));
    const desired = new Map<string, Set<string>>();
    for (const [emoji,user] of actors) {
      if (!desired.has(emoji)) desired.set(emoji,new Set());
      desired.get(emoji)!.add(user);
    }
    // For every actor present on either side, retain a more recent live
    // mutation (including a removal tombstone) instead of stale snapshot data.
    for (const emoji of new Set([...current.keys(), ...desired.keys()])) {
      const before = current.get(emoji) ?? new Set<string>();
      const after = desired.get(emoji) ?? new Set<string>();
      for (const user of new Set([...before,...after])) {
        const key = JSON.stringify([conversationId,messageId,emoji,user]);
        const version = this.reactionVersions.get(key);
        if (version && version.seq > watermark) {
          if (before.has(user)) after.add(user); else after.delete(user);
        } else {
          this.reactionVersions.delete(key);
        }
      }
      if (after.size) desired.set(emoji,after); else desired.delete(emoji);
    }
    this.reactionWatermarks.set(parentKey,watermark);
    this.unavailableReactionWatermarks.delete(parentKey);
    list[index] = {...message, reactionsUnavailable: false, reactions: Object.fromEntries(
      [...desired].map(([emoji,users]) => [emoji,[...users]]))};
    return true;
  }

  public markReactionSnapshotUnavailable(conversationId: string, messageId: string,
      watermark: bigint): boolean {
    const list = this.messages.get(conversationId);
    const index = list?.findIndex(row => row.messageId === messageId) ?? -1;
    if (!list || index < 0) return false;
    const message = list[index];
    const key = JSON.stringify([conversationId,messageId]);
    const complete = this.reactionWatermarks.get(key);
    const unavailable = this.unavailableReactionWatermarks.get(key);
    if (message.deleted || message.seqNumber <= 0n || watermark < message.seqNumber ||
        (complete !== undefined && watermark <= complete) ||
        (unavailable !== undefined && watermark <= unavailable)) return false;
    // This is an availability watermark, not a complete-state or delivery
    // watermark. Live events remain useful, but cannot certify the whole set.
    this.unavailableReactionWatermarks.set(key,watermark);
    list[index] = {...message,reactionsUnavailable:true};
    return true;
  }

  // An equal watermark is a valid receipt for already-known availability,
  // not permission to replace actors or to resurrect stale state.
  public hasReactionSnapshotAt(conversationId: string, messageId: string,
      watermark: bigint, complete: boolean, actors: [string,string][] = []): boolean {
    const parent = this.messages.get(conversationId)?.find(row=>row.messageId===messageId);
    if (!parent || parent.deleted || parent.seqNumber<=0n || watermark<parent.seqNumber) return false;
    const key = JSON.stringify([conversationId,messageId]);
    if (!complete) return !!parent.reactionsUnavailable && this.unavailableReactionWatermarks.get(key)===watermark;
    if (parent.reactionsUnavailable || this.reactionWatermarks.get(key)!==watermark) return false;

    // The equal watermark may be repeated, but contradictory older
    // actors cannot certify success. More recent live mutations take precedence.
    const current=new Map(Object.entries(parent.reactions??{}).map(([emoji,users])=>[emoji,new Set(users)]));
    const desired=new Map<string,Set<string>>();
    for (const [emoji,user] of actors) {
      if (!desired.has(emoji)) desired.set(emoji,new Set());
      desired.get(emoji)!.add(user);
    }
    for (const emoji of new Set([...current.keys(),...desired.keys()])) {
      const before=current.get(emoji)??new Set<string>();
      const after=desired.get(emoji)??new Set<string>();
      for (const user of new Set([...before,...after])) {
        const version=this.reactionVersions.get(JSON.stringify([conversationId,messageId,emoji,user]));
        if (version && version.seq>watermark) continue;
        if (before.has(user)!==after.has(user)) return false;
      }
    }
    return true;
  }

  public getMessages(conversationId: string): StoredMessage[] { return this.messages.get(conversationId) || []; }

  public enqueueOutbox(item: OutboxItem): boolean {
    // First record owns its idempotency identity and exact payload.
    if (this.outbox.some(existing => existing.clientMessageId === item.clientMessageId)) return this.saveOutbox();
    this.validate(item);
    if (this.outbox.length >= MAX_OUTBOX_ITEMS) throw new Error('Outbox is full');
    this.outbox.push({ ...item, payload: new Uint8Array(item.payload) });
    return this.saveOutbox();
  }

  public getPendingOutbox(): OutboxItem[] {
    return this.outbox.map(item => ({ ...item, payload: new Uint8Array(item.payload) }));
  }

  public noteOutboxAttempt(clientMessageId: string): boolean {
    const item = this.outbox.find(record => record.clientMessageId === clientMessageId);
    if (item && item.retryCount < Number.MAX_SAFE_INTEGER) item.retryCount++;
    return this.saveOutbox();
  }

  public settleOutbox(clientMessageId: string): { removed: boolean; durable: boolean } {
    const before = this.outbox;
    this.outbox = this.outbox.filter(item => item.clientMessageId !== clientMessageId);
    const durable = this.saveOutbox();
    if (!durable && this.persistedIds.has(clientMessageId)) {
      // The prior durable image is still known to contain this command.
      // Do not pretend it was removed or dispatch later commands ahead of it.
      this.outbox = before;
      return { removed: false, durable: false };
    }
    // Never-persisted or explicitly memory-only queues can still finish.
    return { removed: true, durable };
  }

  public removeOutbox(clientMessageId: string): boolean {
    return this.settleOutbox(clientMessageId).durable;
  }
}
