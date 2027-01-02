import bcrypt from 'bcryptjs';
import { Frame } from '../protocol/frame.js';
import {
  AuthResultPayload,
  BufferUtil,
  CAP_SELECTED_REACTION_SNAPSHOT,
  CAP_SELECTED_REACTION_RECEIPT,
  CAP_SELECTED_CONTENT_SNAPSHOT,
  CAP_REPLAY_CONTENT,
  decodeContentSnapshot,
  encodeContentSnapshotRequest,
  handshakeGrantedCapabilities,
  CommandPayload,
  CommandResultPayload,
  ConversationEventPayload,
  decodeAuthResult,
  decodeCommandResult,
  decodeConversationEvent,
  decodeMessageSentBody,
  decodeMessageMutationBody,
  decodeReactionBody,
  decodeReactionSnapshotBody,
  decodeError,
  encodeAcknowledge,
  encodeAuthenticate,
  encodeCommand,
  encodeHandshake,
  encodeHeartbeat,
  encodeSubscribe,
} from '../protocol/payloads.js';
import {
  encodeCreateConversationCommand,
  encodeRegisterUserCommand,
  encodeSendMessageCommand,
  encodeAddReactionCommand,
  encodeRemoveReactionCommand,
} from '../protocol/commands.js';
import { ClientErrorCode, CommandType, ConversationType, ErrorCode, EventType, FrameType, MessageDeliveryStatus } from '../protocol/types.js';
import { VibeClientStorage, decodeQueuedSend } from '../storage/storage.js';
import { VibeWebSocketTransport } from '../transport/websocket.js';

export interface VibeClientConfig {
  wsUrl: string;
  deviceId?: string;
  clientVersion?: string;
  heartbeatIntervalMs?: number;
  ackTimeoutMs?: number;
}

export type VibeEventMap = {
  stateChange: (state: string) => void;
  handshakeReady: () => void;
  handshakeFailed: () => void;
  authenticated: (userId: string, token: string) => void;
  authenticationRequired: () => void;
  message: (event: ConversationEventPayload, content: string) => void;
  outboxQueued: (conversationId: string) => void;
  outboxSettled: (conversationId: string) => void;
  outboxDurability: (durable: boolean, pending: number) => void;
  reaction: (convId: string, msgId: string, emoji: string, userId: string, present: boolean) => void;
  reactionStateChanged: (convId: string, msgId: string) => void;
  messageMutated: (convId: string, msgId: string) => void;
  typing: (convId: string, userId: string, typing: boolean) => void;
  error: (code: number, message: string) => void;
  rawFrame: (dir: 'TX' | 'RX', type: string, correlationId: string, size: number, summary: string) => void;
};

export class VibeClient {
  public readonly config: Required<VibeClientConfig>;
  private readonly transport: VibeWebSocketTransport;
  private activeStorage = new VibeClientStorage();
  private accountStores = new Map<string, VibeClientStorage>();
  public get storage(): VibeClientStorage { return this.activeStorage; }
  public get isTransportOpen(): boolean { return this.transport.isOpen(); }
  public get isHandshakeReady(): boolean {
    return this.transport.isOpen() && this.handshakeGeneration===this.authGeneration;
  }
  public get isSessionAuthenticated(): boolean { return this.authReady && this.authenticatedUserId !== null; }
  public get canRefreshReactions(): boolean {
    return this.isTransportOpen && this.isSessionAuthenticated &&
      (this.grantedCapabilities & (CAP_SELECTED_REACTION_SNAPSHOT | CAP_SELECTED_REACTION_RECEIPT)) ===
        (CAP_SELECTED_REACTION_SNAPSHOT | CAP_SELECTED_REACTION_RECEIPT);
  }
  public get canRefreshContent(): boolean {
    return this.isTransportOpen && this.isSessionAuthenticated &&
      (this.grantedCapabilities & CAP_SELECTED_CONTENT_SNAPSHOT) !== 0;
  }
  public get canReauthenticate(): boolean {
    return !this.authReady && !!this.authenticatedUserId && !!this.sessionUsername &&
      this.transport.isOpen() && this.handshakeGeneration===this.authGeneration &&
      this.resumeAttemptGeneration===null;
  }
  private authGeneration = 0;
  private grantedCapabilities = 0;
  private authReady = false;
  private drainingGeneration: number | null = null;
  private drainPromise: Promise<void> | null = null;
  private drainRequestedGeneration: number | null = null;
  private blockedDrainGeneration: number | null = null;

  private correlationSeq = 1n;
  private pendingRequests = new Map<bigint, { resolve: (f: Frame) => void; reject: (err: any) => void; timer: any }>();
  private selectedRefreshes = new Map<bigint, {
    conversationId: string; messageId: string; generation: number; storage: VibeClientStorage;
    resolve: (status: 'complete' | 'unavailable') => void; reject: (error: Error) => void;
    timer: ReturnType<typeof setTimeout>;
  }>();
  private selectedContentRefreshes = new Map<bigint, {
    conversationId:string; messageId:string; generation:number; storage:VibeClientStorage;
    resolve:(status:'applied'|'known'|'unavailable')=>void; reject:(error:Error)=>void;
    timer:ReturnType<typeof setTimeout>;
  }>();
  private listeners: { [K in keyof VibeEventMap]?: VibeEventMap[K][] } = {};

  private authenticatedUserId: string | null = null;
  private sessionToken: string | null = null;
  private sessionUsername: string | null = null;
  private handshakeGeneration: number | null = null;
  private handshakeFailureGeneration: number | null = null;
  private resumeAttemptGeneration: number | null = null;
  private heartbeatTimer: any = null;

  constructor(config: VibeClientConfig) {
    this.config = {
      wsUrl: config.wsUrl,
      deviceId: config.deviceId || `web-${Math.random().toString(36).substring(2, 9)}`,
      clientVersion: config.clientVersion || 'vibe-web-sdk-2.0.0',
      heartbeatIntervalMs: config.heartbeatIntervalMs || 15000,
      ackTimeoutMs: config.ackTimeoutMs || 10000,
    };

    this.transport = new VibeWebSocketTransport(
      this.config.wsUrl,
      this.handleIncomingFrame.bind(this),
      this.handleStateChange.bind(this)
    );
  }

  public on<K extends keyof VibeEventMap>(event: K, listener: VibeEventMap[K]): () => void {
    if (!this.listeners[event]) {
      this.listeners[event] = [];
    }
    const listeners = this.listeners[event]!;
    listeners.push(listener);
    let subscribed = true;
    return () => {
      if (!subscribed) return;
      subscribed = false;
      const index = listeners.indexOf(listener);
      if (index >= 0) listeners.splice(index, 1);
    };
  }

  public emit<K extends keyof VibeEventMap>(event: K, ...args: Parameters<VibeEventMap[K]>): void {
    const list = this.listeners[event];
    if (list) {
      for (const fn of [...list]) {
        // Subscribers observe protocol state; an exception in one UI
        // callback must not turn a locally accepted command into a reject
        // or prevent other observers and the transport drain from running.
        try { (fn as any)(...args); }
        catch { console.warn('Vibe event listener failed:', event); }
      }
    }
  }

  public connect(): void {
    this.transport.connect();
    if (!this.heartbeatTimer) {
      this.heartbeatTimer = setInterval(() => this.sendHeartbeat(), this.config.heartbeatIntervalMs);
    }
  }

  private handleStateChange(state: 'CONNECTING' | 'OPEN' | 'CLOSING' | 'CLOSED'): void {
    if (state === 'CLOSED') {
      // A new socket cannot inherit remote authentication. Keep the known
      // local account and exact outbox, but revoke permission to dispatch.
      this.authReady = false;
      this.authGeneration++;
      this.grantedCapabilities=0;
      this.handshakeGeneration=null;
      this.handshakeFailureGeneration=null;
      this.resumeAttemptGeneration=null;
      this.failPendingRequests(new Error('WebSocket connection closed'));
    }
    this.emit('stateChange', state);
    this.emit('rawFrame', 'TX', 'STATE_CHANGED', '0', 0, `WebSocket transport state -> ${state}`);
    if (state === 'OPEN') this.sendHandshake();
  }

  /**
   * Wait for an accepted protocol handshake on the current connection.
   * A transport OPEN event alone does not authorize initial credentials.
   * All subscriptions and the timeout are cleaned up on every exit.
   */
  public waitForHandshake(timeoutMs = this.config.ackTimeoutMs): Promise<void> {
    if (this.isHandshakeReady) return Promise.resolve();
    if (this.transport.isOpen() && this.handshakeFailureGeneration===this.authGeneration)
      return Promise.reject(new Error('Protocol handshake rejected'));
    if (!Number.isFinite(timeoutMs) || timeoutMs<=0)
      return Promise.reject(new Error('Invalid handshake timeout'));
    return new Promise<void>((resolve,reject)=>{
      let settled=false;
      let timer: ReturnType<typeof setTimeout> | undefined;
      const unsubscribe: Array<()=>void>=[];
      const finish=(error?:Error)=>{
        if(settled)return;
        settled=true;
        if(timer!==undefined)clearTimeout(timer);
        for(const off of unsubscribe)off();
        if(error)reject(error);
        else resolve();
      };
      unsubscribe.push(this.on('handshakeReady',()=>{
        if(this.isHandshakeReady)finish();
      }));
      unsubscribe.push(this.on('handshakeFailed',()=>finish(new Error('Protocol handshake rejected'))));
      unsubscribe.push(this.on('stateChange',state=>{
        if(state==='CLOSED'||state==='CLOSING')finish(new Error('Connection closed during handshake'));
      }));
      timer=setTimeout(()=>finish(new Error('Protocol handshake timed out')),timeoutMs);
      if(this.isHandshakeReady)finish();
      else if(this.transport.isOpen() && this.handshakeFailureGeneration===this.authGeneration)
        finish(new Error('Protocol handshake rejected'));
    });
  }

  private sendHandshake(): void {
    const generation=this.authGeneration;
    this.grantedCapabilities=0;
    this.handshakeGeneration=null;
    this.handshakeFailureGeneration=null;
    const cid = this.nextCorrelationId();
    const payload = encodeHandshake({
      clientVersionNumber: 1,
      clientVersionString: this.config.clientVersion,
      deviceId: this.config.deviceId,
      flags: CAP_SELECTED_REACTION_SNAPSHOT | CAP_SELECTED_REACTION_RECEIPT | CAP_SELECTED_CONTENT_SNAPSHOT | CAP_REPLAY_CONTENT,
    });
    const frame = Frame.create(FrameType.HANDSHAKE, cid, payload);
    this.send(frame, cid).then(ack => {
      if (generation!==this.authGeneration || !this.transport.isOpen()) return;
      if (ack.header.type!==FrameType.HANDSHAKE_ACK || ack.header.correlationId!==cid) {
        this.handshakeFailureGeneration=generation;
        this.emit('handshakeFailed');
        return;
      }
      this.grantedCapabilities=handshakeGrantedCapabilities(ack.payload) & (CAP_SELECTED_REACTION_SNAPSHOT | CAP_SELECTED_REACTION_RECEIPT | CAP_SELECTED_CONTENT_SNAPSHOT | CAP_REPLAY_CONTENT);
      this.handshakeGeneration=generation;
      this.emit('handshakeReady');
      this.emit('rawFrame', 'RX', 'HANDSHAKE_ACK', cid.toString(), ack.payload.length, 'Handshake accepted by server');
      if (!this.canReauthenticate) return;
      if (this.sessionToken) void this.resumeSameAccount(this.sessionToken,true);
      else this.emit('authenticationRequired');
    }).catch(() => {
      if(generation!==this.authGeneration||!this.transport.isOpen())return;
      this.handshakeFailureGeneration=generation;
      this.emit('handshakeFailed');
    });
  }

  /**
   * Confirm the same known account on a new negotiated socket. Do not
   * replace the active storage while a token or password is being checked.
   * Only a same-owner AUTH_RESULT may release the original FIFO.
   */
  private async resumeSameAccount(credential:string,isToken:boolean):Promise<boolean> {
    if(!this.canReauthenticate || !credential)return false;
    const owner=this.authenticatedUserId!, username=this.sessionUsername!;
    const storage=this.activeStorage, generation=this.authGeneration;
    const current=()=>generation===this.authGeneration && storage===this.activeStorage &&
      owner===this.authenticatedUserId && username===this.sessionUsername && this.transport.isOpen();
    this.resumeAttemptGeneration=generation;
    let accepted=false;
    try{
      const cid=this.nextCorrelationId();
      const frame=Frame.create(FrameType.AUTHENTICATE,cid,encodeAuthenticate({
        authMethod:isToken?0x02:0x01,username,credential,deviceId:this.config.deviceId,
      }));
      const response=await this.send(frame,cid);
      if(!current())return false;
      if(response.header.type!==FrameType.AUTH_RESULT || response.header.correlationId!==cid)return false;
      const result=decodeAuthResult(response.payload);
      if(result.status!==0 || result.userId!==owner){
        // An explicitly rejected or foreign token is not reusable. The
        // original queue remains available for a same-account password retry.
        if(isToken)this.sessionToken=null;
        return false;
      }
      await storage.refreshSharedOutbox();
      if(!current())return false;
      this.sessionToken=result.token||null;
      this.authReady=true;
      accepted=true;
      this.emit('authenticated',owner,result.token);
      if(!current())return false;
      this.reportOutboxDurability(storage.outboxDurable);
      if(!current())return false;
      this.resubscribeConversations();
      void this.drainOutbox();
      return true;
    }catch{
      return false;
    }finally{
      if(this.resumeAttemptGeneration===generation)this.resumeAttemptGeneration=null;
      if(!accepted && current()) this.emit('authenticationRequired');
    }
  }

  /** Password is transient, never saved. Its result must prove the existing owner. */
  public reauthenticate(password:string):Promise<boolean>{
    return this.resumeSameAccount(password,false);
  }

  private sendHeartbeat(): void {
    if (this.transport.isOpen()) {
      const cid = this.nextCorrelationId();
      const payload = encodeHeartbeat(BigInt(Date.now()));
      const frame = Frame.create(FrameType.HEARTBEAT, cid, payload);
      this.transport.send(frame);
    }
  }

  public async register(username: string, password: string, displayName: string, bio = '', avatarUrl = ''): Promise<AuthResultPayload> {
    if (bcrypt.truncates(password)) {
      throw new RangeError('Registration passwords must not exceed 72 UTF-8 bytes.');
    }
    const salt = await bcrypt.genSalt(10);
    // The Java SDK/server use jBCrypt's v2a format. Generate the same variant.
    const passwordHash = await bcrypt.hash(password, '$2a$' + salt.slice(4));
    const clientMsgId = `reg-${Math.random().toString(36).substring(2, 9)}`;
    const userId = `u-${Math.random().toString(36).substring(2, 9)}`;
    const cmdBody = encodeRegisterUserCommand({
      commandId: this.randomUUID(),
      timestamp: BigInt(Date.now()),
      callerUserId: userId,
      callerDeviceId: this.config.deviceId,
      clientMessageId: clientMsgId,
      username,
      passwordHash,
      displayName,
      bio,
      avatarUrl,
    });

    const cmdPayload = encodeCommand({
      commandType: CommandType.REGISTER_USER,
      clientMessageId: clientMsgId,
      conversationId: null,
      body: cmdBody,
    });

    const cid = this.nextCorrelationId();
    const frame = Frame.create(FrameType.COMMAND, cid, cmdPayload);
    const resp = await this.send(frame, cid);

    if (resp.header.type === FrameType.COMMAND_RESULT) {
      const res = decodeCommandResult(resp.payload);
      if (res.status === 0) {
        return this.login(username, password);
      } else {
        const errMsg = new TextDecoder().decode(res.payload);
        return { status: 1, userId: '', token: '', tokenExpiresAt: 0n, errorCode: res.errorCode, errorMessage: errMsg };
      }
    }
    throw new Error(`Unexpected response type: ${resp.header.type}`);
  }

  public async login(username: string, credential: string, isToken = false): Promise<AuthResultPayload> {
    const generation = ++this.authGeneration;
    this.authReady = false;
    this.authenticatedUserId = null;
    this.sessionToken = null;
    this.sessionUsername = null;
    this.resumeAttemptGeneration=null;
    this.activeStorage = new VibeClientStorage();
    this.failPendingRequests(new Error('Authentication scope changed'));
    const cid = this.nextCorrelationId();
    const payload = encodeAuthenticate({
      authMethod: isToken ? 0x02 : 0x01,
      username,
      credential,
      deviceId: this.config.deviceId,
    });
    const frame = Frame.create(FrameType.AUTHENTICATE, cid, payload);
    const resp = await this.send(frame, cid);

    if (generation !== this.authGeneration) throw new Error('Authentication scope changed');
    if (resp.header.type === FrameType.AUTH_RESULT) {
      const result = decodeAuthResult(resp.payload);
      if (result.status === 0) {
        if (!result.userId) throw new Error('Missing authenticated user identity');
        let storage = this.accountStores.get(result.userId);
        if (!storage) {
          storage = new VibeClientStorage(this.accountStoragePrefix(result.userId), result.userId);
          this.accountStores.set(result.userId, storage);
        }
        await storage.refreshSharedOutbox();
        if (generation !== this.authGeneration) throw new Error('Authentication scope changed');
        this.authenticatedUserId = result.userId;
        this.sessionToken = result.token;
        this.sessionUsername = username;
        this.activeStorage = storage;
        this.authReady = true;
        this.emit('authenticated', result.userId, result.token);
        this.reportOutboxDurability(storage.outboxDurable);
        this.resubscribeConversations();
        void this.drainOutbox();
      }
      return result;
    }
    throw new Error(`Unexpected auth response type: ${resp.header.type}`);
  }

  private accountStoragePrefix(userId: string): string | null {
    try {
      const url = new URL(this.config.wsUrl);
      // Query strings/userinfo may contain credentials or tenant routing.
      // Keep those endpoints memory-only rather than storing or conflating them.
      if (url.username || url.password || url.search || url.hash ||
          (url.protocol !== 'ws:' && url.protocol !== 'wss:')) return null;
      return `vibe_outbox_v2:${encodeURIComponent(JSON.stringify([url.origin + url.pathname, userId]))}:`;
    } catch {
      return null;
    }
  }

  /** Storage recovery is deliberately separate from transport retry. */
  public async retryOutboxStorage(): Promise<boolean> {
    this.ensureAuth();
    const storage=this.activeStorage, generation=this.authGeneration;
    const owner=this.authenticatedUserId;
    const durable=await storage.retrySharedOutboxPersistence();
    if (generation!==this.authGeneration || storage!==this.activeStorage || owner!==this.authenticatedUserId) {
      return false;
    }
    this.reportOutboxDurability(durable);
    return durable;
  }

  private reportOutboxDurability(durable: boolean): void {
    this.emit('outboxDurability', durable, this.storage.pendingOutboxCount);
    if (!durable) this.emit('error', ClientErrorCode.OUTBOX_STORAGE_UNAVAILABLE,
      'Outbox changes are retained in memory; reload durability is unavailable.');
  }

  public async createConversation(type: ConversationType, title: string, memberUserIds: string[]): Promise<string> {
    this.ensureAuth();
    const convId = this.randomUUID();
    const clientMsgId = `c-${Math.random().toString(36).substring(2, 9)}`;
    const members = Array.from(new Set([...memberUserIds, this.authenticatedUserId!]));

    const cmdBody = encodeCreateConversationCommand({
      commandId: this.randomUUID(),
      timestamp: BigInt(Date.now()),
      callerUserId: this.authenticatedUserId!,
      callerDeviceId: this.config.deviceId,
      clientMessageId: clientMsgId,
      conversationId: convId,
      convType: type,
      title,
      memberUserIds: members,
    });

    const cmdPayload = encodeCommand({
      commandType: CommandType.CREATE_CONVERSATION,
      clientMessageId: clientMsgId,
      conversationId: convId,
      body: cmdBody,
    });

    const cid = this.nextCorrelationId();
    const frame = Frame.create(FrameType.COMMAND, cid, cmdPayload);
    const resp = await this.send(frame, cid);

    if (resp.header.type === FrameType.COMMAND_RESULT) {
      const res = decodeCommandResult(resp.payload);
      if (res.status === 0) {
        this.storage.saveConversation({
          conversationId: convId,
          type,
          title,
          createdAt: Date.now(),
          lastSeq: 0n,
          unreadCount: 0,
        });
        this.subscribe(convId);
        return convId;
      }
      throw new Error(`Create conversation failed: ${res.errorCode}`);
    }
    throw new Error(`Unexpected frame type: ${resp.header.type}`);
  }

  public async sendMessage(conversationId: string, content: string,
      options: {waitForDrain?: boolean; replyToMessageId?: string} = {}): Promise<string> {
    this.ensureAuth();
    const messageId = this.randomUUID();
    const clientMsgId = `m-${this.randomUUID()}`;
    const createdAt = Date.now();
    const replyToMessageId = options.replyToMessageId?.toLowerCase();

    const cmdBody = encodeSendMessageCommand({
      commandId: this.randomUUID(),
      timestamp: BigInt(createdAt),
      callerUserId: this.authenticatedUserId!,
      callerDeviceId: this.config.deviceId,
      clientMessageId: clientMsgId,
      messageId,
      conversationId,
      content,
      replyToMessageId,
    });

    const cmdPayload = encodeCommand({
      commandType: CommandType.SEND_MESSAGE,
      clientMessageId: clientMsgId,
      conversationId,
      body: cmdBody,
    });

    const storage = this.activeStorage;
    const generation = this.authGeneration;
    const owner = this.authenticatedUserId;
    const sameScope = () => generation === this.authGeneration &&
      storage === this.activeStorage && owner === this.authenticatedUserId;
    const durable = await storage.enqueueSharedOutbox({
      clientMessageId: clientMsgId,
      commandType: CommandType.SEND_MESSAGE,
      conversationId,
      payload: cmdPayload,
      createdAt,
      retryCount: 0,
    });
    storage.saveMessage({
      messageId,
      conversationId,
      senderId: owner!,
      seqNumber: 0n,
      content,
      ...(replyToMessageId === undefined ? {} : {replyToMessageId}),
      timestamp: createdAt,
      status: MessageDeliveryStatus.PENDING_OUTBOX,
    });
    if (sameScope()) this.emit('outboxQueued', conversationId);
    if (sameScope()) this.reportOutboxDurability(durable);
    if (sameScope() && this.authReady && this.transport.isOpen()) {
      const draining = this.drainOutbox();
      if (options.waitForDrain !== false) await draining;
    }
    return messageId;
  }

  public addReaction(conversationId: string, messageId: string, emoji: string): Promise<void> {
    return this.setReaction(conversationId, messageId, emoji, true);
  }

  public removeReaction(conversationId: string, messageId: string, emoji: string): Promise<void> {
    return this.setReaction(conversationId, messageId, emoji, false);
  }

  private async setReaction(conversationId: string, messageId: string, emoji: string, present: boolean): Promise<void> {
    this.ensureAuth();
    if (!this.authReady || !this.transport.isOpen()) throw new Error('Reaction requires an authenticated live connection');
    const owner = this.authenticatedUserId!;
    const storage = this.activeStorage;
    const generation = this.authGeneration;
    const validUuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
    const encoded = new TextEncoder().encode(emoji);
    if (!validUuid.test(conversationId) || !validUuid.test(messageId) ||
        !encoded.length || encoded.length > 65535 ||
        new TextDecoder('utf-8', {fatal: true, ignoreBOM: true}).decode(encoded) !== emoji) {
      throw new Error('Invalid reaction target or emoji');
    }
    conversationId = conversationId.toLowerCase();
    messageId = messageId.toLowerCase();
    const target = storage.getMessages(conversationId).find(m => m.messageId === messageId);
    if (!target || target.deleted || target.seqNumber <= 0n) throw new Error('Reaction target is not committed in this conversation');
    const clientMessageId = `r-${this.randomUUID()}`;
    const type = present ? CommandType.ADD_REACTION : CommandType.REMOVE_REACTION;
    const args = {commandId: this.randomUUID(), timestamp: BigInt(Date.now()), callerUserId: owner,
      callerDeviceId: this.config.deviceId, clientMessageId, conversationId, messageId, emoji};
    const body = present ? encodeAddReactionCommand(args) : encodeRemoveReactionCommand(args);
    const cid = this.nextCorrelationId();
    const request = Frame.create(FrameType.COMMAND, cid,
      encodeCommand({commandType: type, clientMessageId, conversationId, body}));
    const response = await this.send(request, cid);
    if (generation !== this.authGeneration || storage !== this.activeStorage ||
        owner !== this.authenticatedUserId || !this.authReady || !this.transport.isOpen()) {
      throw new Error('Reaction authentication scope changed');
    }
    if (response.header.type !== FrameType.COMMAND_RESULT || response.header.correlationId !== cid) {
      throw new Error('Reaction receipt not confirmed');
    }
    const ack = decodeCommandResult(response.payload);
    if (response.payload.length !== 23 + ack.payload.length || ack.status !== 0 ||
        ack.errorCode !== 0 || ack.assignedSeq <= target.seqNumber ||
        ack.payload.length !== 2 || ack.payload[0] !== 79 || ack.payload[1] !== 75) {
      throw new Error('Reaction receipt not confirmed');
    }
    if (!storage.applyReaction(conversationId, messageId, emoji, owner, ack.assignedSeq, present)) {
      throw new Error('Reaction receipt conflicts with local delivery state');
    }
    this.emit('reaction', conversationId, messageId, emoji, owner, present);
  }

  public subscribe(conversationId: string, lastSeq = 0n): void {
    const cid = this.nextCorrelationId();
    const payload = encodeSubscribe({
      conversationId,
      lastKnownSeq: lastSeq,
      limit: 100,
      reactionParents: this.storage.getMessages(conversationId)
        .filter(row => !row.deleted && row.seqNumber > 0n && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(row.messageId))
        .slice(-100).map(row => row.messageId),
    });
    const frame = Frame.create(FrameType.SUBSCRIBE, cid, payload);
    this.transport.send(frame);
  }

  public refreshReactions(conversationId: string, messageId: string): Promise<'complete' | 'unavailable'> {
    if (!this.canRefreshReactions) throw new Error('Reaction refresh requires a negotiated live session');
    const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
    if (!uuid.test(conversationId) || !uuid.test(messageId) ||
        !this.storage.getMessages(conversationId).some(row => row.messageId === messageId && !row.deleted && row.seqNumber > 0n &&
          [MessageDeliveryStatus.COMMITTED,MessageDeliveryStatus.DELIVERED,MessageDeliveryStatus.READ].includes(row.status)))
      throw new Error('Reaction refresh requires a known committed message');
    const payload = encodeSubscribe({conversationId, lastKnownSeq: 0n, limit: 0,
      reactionParents: [messageId], snapshotOnly: true});
    if (this.selectedRefreshes.size>=32 || [...this.selectedRefreshes.values()].some(request=>
        request.conversationId===conversationId && request.messageId===messageId))
      throw new Error('Reaction refresh already pending or at capacity');
    // Signed wire IDs reserve a separate namespace for selected receipts;
    // even expired error responses cannot reach unrelated session listeners.
    const cid=-this.nextCorrelationId();
    return new Promise((resolve,reject)=>{
      const timer=setTimeout(()=>{
        this.selectedRefreshes.delete(cid);
        reject(new Error('Reaction refresh timed out'));
      },this.config.ackTimeoutMs);
      this.selectedRefreshes.set(cid,{conversationId,messageId,generation:this.authGeneration,
        storage:this.activeStorage,resolve,reject,timer});
      try {
        if (!this.transport.send(Frame.create(FrameType.SUBSCRIBE,cid,payload)))
          throw new Error('Reaction refresh could not be sent');
      } catch {
        clearTimeout(timer);
        this.selectedRefreshes.delete(cid);
        reject(new Error('Reaction refresh could not be sent'));
      }
    });
  }

  /** Reconcile a known message without replaying or acknowledging a conversation. */
  public refreshMessageContent(conversationId:string,messageId:string):Promise<'applied'|'known'|'unavailable'> {
    if(!this.canRefreshContent)throw new Error('Content refresh requires a negotiated live session');
    const payload=encodeContentSnapshotRequest(conversationId,messageId);
    const row=this.storage.getMessages(conversationId).find(m=>m.messageId===messageId);
    if(!row||row.seqNumber<=0n||![MessageDeliveryStatus.COMMITTED,MessageDeliveryStatus.DELIVERED,MessageDeliveryStatus.READ].includes(row.status))
      throw new Error('Content refresh requires a known committed message');
    if(this.selectedContentRefreshes.size>=32||[...this.selectedContentRefreshes.values()].some(r=>
      r.conversationId===conversationId&&r.messageId===messageId))
      throw new Error('Content refresh already pending or at capacity');
    const cid=-this.nextCorrelationId();
    return new Promise((resolve,reject)=>{
      const timer=setTimeout(()=>{
        this.selectedContentRefreshes.delete(cid);
        reject(new Error('Content refresh timed out'));
      },this.config.ackTimeoutMs);
      this.selectedContentRefreshes.set(cid,{conversationId,messageId,generation:this.authGeneration,storage:this.activeStorage,
        resolve,reject,timer});
      try{
        if(!this.transport.send(Frame.create(FrameType.CONTENT_SNAPSHOT_REQUEST,cid,payload)))
          throw new Error('Content refresh could not be sent');
      }catch{
        clearTimeout(timer);
        this.selectedContentRefreshes.delete(cid);
        reject(new Error('Content refresh could not be sent'));
      }
    });
  }

  private refreshKnownContent():void {
    if(!this.canRefreshContent)return;
    const storage=this.activeStorage,generation=this.authGeneration;
    const uuid=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
    // Bound the reconnect work globally, not per conversation. Older
    // known parents remain available through the explicit query method.
    let count=0;
    for(const conv of storage.getAllConversations()){
      if(!uuid.test(conv.conversationId))continue;
      const rows=storage.getMessages(conv.conversationId);
      for(let i=rows.length-1;i>=0;i--){
        if(count>=32||generation!==this.authGeneration||storage!==this.activeStorage||!this.canRefreshContent)return;
        const row=rows[i];
        if(row.deleted||row.seqNumber<=0n||!uuid.test(row.messageId)||
          ![MessageDeliveryStatus.COMMITTED,MessageDeliveryStatus.DELIVERED,MessageDeliveryStatus.READ].includes(row.status))continue;
        try{void this.refreshMessageContent(conv.conversationId,row.messageId).catch(()=>{});count++;}
        catch{/* Invalid local cache entry or already pending. */}
      }
    }
  }

  private resubscribeConversations(): void {
    for (const conv of this.storage.getAllConversations()) {
      // Conversation metadata is an optional local cache, independently
      // of the validated outbox. A damaged entry cannot abort recovery.
      if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(conv.conversationId)) continue;
      try { this.subscribe(conv.conversationId, conv.lastSeq); }
      catch { /* Ignore this cache entry; continue with the durable queue. */ }
    }
    this.refreshKnownContent();
  }

  private acceptReactionSnapshot(event: ConversationEventPayload,
      body: ReturnType<typeof decodeReactionSnapshotBody>): 'complete' | 'unavailable' {
    if (event.senderUserId !== '') throw new Error('Invalid reaction snapshot sender');
    if (!body.complete) {
      if (this.storage.markReactionSnapshotUnavailable(event.conversationId,body.messageId,event.seqNumber))
        this.emit('reactionStateChanged',event.conversationId,body.messageId);
      else if (!this.storage.hasReactionSnapshotAt(event.conversationId,body.messageId,event.seqNumber,false))
        throw new Error('Stale reaction snapshot');
      return 'unavailable';
    }
    const before=this.storage.getMessages(event.conversationId)
      .find(row=>row.messageId===body.messageId)?.reactions ?? {};
    if (!this.storage.applyReactionSnapshot(event.conversationId,body.messageId,event.seqNumber,body.actors)) {
      if (this.storage.hasReactionSnapshotAt(event.conversationId,body.messageId,event.seqNumber,true,body.actors)) return 'complete';
      throw new Error('Stale reaction snapshot');
    }
    const after=this.storage.getMessages(event.conversationId)
      .find(row=>row.messageId===body.messageId)?.reactions ?? {};
    for (const emoji of new Set([...Object.keys(before),...Object.keys(after)])) {
      const previous=new Set(Object.prototype.hasOwnProperty.call(before,emoji)?before[emoji]:[]);
      const current=new Set(Object.prototype.hasOwnProperty.call(after,emoji)?after[emoji]:[]);
      for (const user of previous) if(!current.has(user))
        this.emit('reaction',event.conversationId,body.messageId,emoji,user,false);
      for (const user of current) if(!previous.has(user))
        this.emit('reaction',event.conversationId,body.messageId,emoji,user,true);
    }
    this.emit('reactionStateChanged',event.conversationId,body.messageId);
    return 'complete';
  }

  private handleIncomingFrame(frame: Frame): void {
    const cid = frame.header.correlationId;
    const contentRefresh=this.selectedContentRefreshes.get(cid);
    if(contentRefresh){
      clearTimeout(contentRefresh.timer);
      this.selectedContentRefreshes.delete(cid);
      try{
        if(!this.canRefreshContent||contentRefresh.generation!==this.authGeneration||contentRefresh.storage!==this.activeStorage)
          throw new Error('Content refresh scope changed');
        if(frame.header.type===FrameType.ERROR){
          const error=decodeError(frame.payload);
          if(error.errorCode===ErrorCode.DOMAIN_MESSAGE_NOT_FOUND){contentRefresh.resolve('unavailable');return;}
          throw new Error('Content refresh was not confirmed');
        }
        if(frame.header.type!==FrameType.CONTENT_SNAPSHOT_RESULT)throw new Error('Invalid content refresh frame');
        const body=decodeContentSnapshot(frame.payload);
        if(body.conversationId!==contentRefresh.conversationId||body.messageId!==contentRefresh.messageId)
          throw new Error('Content refresh identity mismatch');
        const row=contentRefresh.storage.getMessages(body.conversationId).find(m=>m.messageId===body.messageId);
        if(!row||row.seqNumber!==body.sendSeq||row.senderId!==body.senderUserId||row.replyToMessageId!==body.replyToMessageId)
          throw new Error('Content refresh does not match known message');
        if(row.mutationSeq!==undefined&&body.mutationSeq<row.mutationSeq)throw new Error('Stale content refresh');
        const applied=contentRefresh.storage.applyMessageMutation(body.conversationId,body.messageId,
          body.mutationActorUserId,body.mutationSeq,body.deleted?null:body.content);
        if(applied==='rejected')throw new Error('Content refresh conflicts with known state');
        if(applied==='applied')this.emit('messageMutated',body.conversationId,body.messageId);
        contentRefresh.resolve(applied);
      }catch(error){contentRefresh.reject(error instanceof Error?error:new Error('Invalid content refresh'));}
      return;
    }
    // A content query is never an ordinary delivered event.
    if(frame.header.type===FrameType.CONTENT_SNAPSHOT_RESULT)return;
    const refresh=this.selectedRefreshes.get(cid);
    if (refresh) {
      clearTimeout(refresh.timer);
      this.selectedRefreshes.delete(cid);
      try {
        if (!this.authReady || !this.transport.isOpen() || refresh.generation!==this.authGeneration || refresh.storage!==this.activeStorage ||
            frame.header.type!==FrameType.CONVERSATION_EVENT) throw new Error('Reaction refresh was not confirmed');
        const event=decodeConversationEvent(frame.payload);
        if (event.eventType!==EventType.REACTION_SNAPSHOT || event.conversationId!==refresh.conversationId)
          throw new Error('Reaction refresh scope mismatch');
        const body=decodeReactionSnapshotBody(event.payload);
        if (body.messageId!==refresh.messageId) throw new Error('Reaction refresh parent mismatch');
        refresh.resolve(this.acceptReactionSnapshot(event,body));
      } catch(error) {refresh.reject(error instanceof Error?error:new Error('Invalid reaction refresh'));}
      return;
    }
    // Late, duplicate or unsolicited correlated snapshots cannot mutate
    // state in a different request/account. Normal delivery uses ID zero.
    if (cid<0n || (cid!==0n && frame.header.type===FrameType.CONVERSATION_EVENT)) return;
    const pending = this.pendingRequests.get(cid);
    if (pending) {
      clearTimeout(pending.timer);
      this.pendingRequests.delete(cid);
      pending.resolve(frame);
    }

    this.emit('rawFrame', 'RX', FrameType[frame.header.type] || `0x${frame.header.type.toString(16)}`, cid.toString(), frame.payload.length, `Received frame`);

    switch (frame.header.type) {
      case FrameType.CONVERSATION_EVENT: {
        if (!this.authReady) break;
        let event: ConversationEventPayload;
        try { event = decodeConversationEvent(frame.payload); } catch { break; }
        if (event.eventType === EventType.MESSAGE_SENT) {
          // The durable event identity and original message identity are
          // distinct. The inner UUID reconciles the optimistic message row.
          let body: ReturnType<typeof decodeMessageSentBody>;
          try { body = decodeMessageSentBody(event.payload, this.isHandshakeReady &&
            this.isSessionAuthenticated && (this.grantedCapabilities & CAP_REPLAY_CONTENT) !== 0); }
          catch { break; } // Malformed events must not advance delivery ACKs.
          const { messageId, content, replyToMessageId, replayContent } = body;
          const existing = this.storage.getMessages(event.conversationId).find(row => row.messageId === messageId);
          if (existing && (existing.senderId !== event.senderUserId ||
              (!replayContent && existing.content !== content) ||
              existing.replyToMessageId !== replyToMessageId ||
              (existing.seqNumber !== 0n && existing.seqNumber !== event.seqNumber))) break;

          let staleReplay = false;
          if (replayContent) {
            const snapshot = replayContent;
            if (snapshot.conversationId !== event.conversationId || snapshot.messageId !== messageId ||
                snapshot.sendSeq !== event.seqNumber || snapshot.senderUserId !== event.senderUserId ||
                snapshot.replyToMessageId !== replyToMessageId ||
                (!snapshot.deleted && snapshot.mutationActorUserId !== snapshot.senderUserId) ||
                content !== (snapshot.deleted ? '[Message deleted]' : snapshot.content)) break;
            const prior = existing?.mutationSeq;
            staleReplay = prior !== undefined && prior > snapshot.mutationSeq;
            if (prior === snapshot.mutationSeq && existing &&
                (!!existing.deleted !== snapshot.deleted || existing.mutationSender !== snapshot.mutationActorUserId ||
                 (!snapshot.deleted && existing.content !== snapshot.content))) break;
            if (!staleReplay && existing?.deleted && prior !== snapshot.mutationSeq) break;
          }

          if (!staleReplay) this.storage.saveMessage({
            messageId,
            conversationId: event.conversationId,
            senderId: event.senderUserId,
            seqNumber: event.seqNumber,
            content,
            ...(replyToMessageId === undefined ? {} : {replyToMessageId}),
            timestamp: Number(event.timestamp),
            status: MessageDeliveryStatus.DELIVERED,
          });

          if (replayContent && !staleReplay) {
            const applied = this.storage.applyMessageMutation(event.conversationId, messageId,
              replayContent.mutationActorUserId, replayContent.mutationSeq,
              replayContent.deleted ? null : replayContent.content);
            if (applied === 'rejected') break;
          }

          // Acknowledge the immutable send sequence, never the mutation watermark.
          const ackCid = this.nextCorrelationId();
          const ackPayload = encodeAcknowledge({
            conversationId: event.conversationId,
            ackType: 0x01, // DELIVERED
            upToSeq: event.seqNumber,
            ackTimestamp: BigInt(Date.now()),
          });
          this.transport.send(Frame.create(FrameType.ACKNOWLEDGE, ackCid, ackPayload));

          const accepted = this.storage.getMessages(event.conversationId).find(row=>row.messageId===messageId);
          this.emit('message', event, accepted?.content ?? content);
        } else if (event.eventType === EventType.MESSAGE_EDITED || event.eventType === EventType.MESSAGE_DELETED) {
          let mutation: ReturnType<typeof decodeMessageMutationBody>;
          try { mutation=decodeMessageMutationBody(event.payload,event.eventType===EventType.MESSAGE_DELETED); }
          catch { break; }
          const result=this.storage.applyMessageMutation(event.conversationId,mutation.messageId,
            event.senderUserId,event.seqNumber,mutation.content);
          if (result==='rejected') break;
          this.transport.send(Frame.create(FrameType.ACKNOWLEDGE,this.nextCorrelationId(),encodeAcknowledge({
            conversationId:event.conversationId,ackType:0x01,upToSeq:event.seqNumber,ackTimestamp:BigInt(Date.now()),
          })));
          if (result==='applied') this.emit('messageMutated',event.conversationId,mutation.messageId);
        } else if (event.eventType === EventType.REACTION_SNAPSHOT) {
          try { this.acceptReactionSnapshot(event,decodeReactionSnapshotBody(event.payload)); }
          catch { /* Invalid or stale snapshot does not mutate state. */ }
          // Never acknowledge unrelated messages or mutations at the watermark.
        } else if (event.eventType === EventType.REACTION_ADDED || event.eventType === EventType.REACTION_REMOVED) {
          let body: ReturnType<typeof decodeReactionBody>;
          try { body = decodeReactionBody(event.payload); } catch { break; }
          const present = event.eventType === EventType.REACTION_ADDED;
          if (!this.storage.applyReaction(event.conversationId, body.messageId, body.emoji,
              event.senderUserId, event.seqNumber, present)) break;
          this.transport.send(Frame.create(FrameType.ACKNOWLEDGE, this.nextCorrelationId(), encodeAcknowledge({
            conversationId: event.conversationId, ackType: 0x01, upToSeq: event.seqNumber,
            ackTimestamp: BigInt(Date.now()),
          })));
          this.emit('reaction', event.conversationId, body.messageId, body.emoji, event.senderUserId, present);
        }
        break;
      }
      case FrameType.ERROR: {
        const err = decodeError(frame.payload);
        this.emit('error', err.errorCode, err.message);
        break;
      }
    }
  }

  public send(frame: Frame, correlationId: bigint): Promise<Frame> {
    return new Promise((resolve, reject) => {
      if (!this.transport.isOpen()) {
        return reject(new Error('Transport is not open'));
      }

      const timer = setTimeout(() => {
        this.pendingRequests.delete(correlationId);
        reject(new Error(`Request ${correlationId} timed out`));
      }, this.config.ackTimeoutMs);

      this.pendingRequests.set(correlationId, { resolve, reject, timer });
      this.emit('rawFrame', 'TX', FrameType[frame.header.type] || `0x${frame.header.type.toString(16)}`, correlationId.toString(), frame.payload.length, `Sent frame`);
      if (!this.transport.send(frame)) {
        clearTimeout(timer);
        this.pendingRequests.delete(correlationId);
        reject(new Error('Transport did not accept the frame'));
      }
    });
  }

  private drainOutbox(): Promise<void> {
    const generation = this.authGeneration;
    if (!this.authenticatedUserId || !this.authReady || !this.transport.isOpen() ||
        this.blockedDrainGeneration === generation) return Promise.resolve();
    if (this.drainingGeneration === generation && this.drainPromise) {
      this.drainRequestedGeneration = generation;
      return this.drainPromise;
    }
    this.drainingGeneration = generation;
    const pending = this.drainForGeneration(generation);
    this.drainPromise = pending;
    return pending;
  }

  private async drainForGeneration(generation: number): Promise<void> {
    const storage = this.activeStorage;
    const userId = this.authenticatedUserId;
    const current = () => generation === this.authGeneration && storage === this.activeStorage &&
      this.authReady && this.transport.isOpen() && userId === this.authenticatedUserId;
    let unsettledHead = false;
    try {
      if (!userId || !current()) return;
      do {
      if (this.drainRequestedGeneration === generation) this.drainRequestedGeneration = null;
      await storage.withSharedDrain(async () => {
      while (current()) {
        const attempt = await storage.nextSharedOutboxAttempt();
        if (!current()) return;
        const item = attempt.item;
        if (!item) {
          if (storage.getPendingOutbox().length) this.reportOutboxDurability(attempt.durable);
          return;
        }
        unsettledHead = true;
        const message = decodeQueuedSend(item, userId);
        this.reportOutboxDurability(attempt.durable);
        if (!current()) return;
        const cid = this.nextCorrelationId();
        const frame = Frame.create(FrameType.COMMAND, cid, item.payload);
        const response = await this.send(frame, cid);
        if (!current()) return;
        if (response.header.type !== FrameType.COMMAND_RESULT ||
            response.header.correlationId !== cid) return;
        const ack = decodeCommandResult(response.payload);
        if (response.payload.length !== 23 + ack.payload.length) return;
        const accepted = ack.status === 0 && ack.errorCode === 0;
        // Only canonical, definitive business rejections may consume a
        // correlated command. Timeout, overload, unknown and malformed
        // results leave the exact original payload available for reconciliation.
        const rejected = ack.status === 1 && ack.assignedSeq === -1n &&
          ack.errorCode >= ErrorCode.DOMAIN_USER_NOT_FOUND &&
          ack.errorCode <= ErrorCode.DOMAIN_INVALID_INPUT;
        if (!accepted && !rejected) return;
        if (accepted) {
          const identity = new TextEncoder().encode(message.messageId);
          if (ack.assignedSeq <= 0n || ack.payload.length !== identity.length ||
              !identity.every((byte, index) => ack.payload[index] === byte)) return;
        }
        const existing = storage.getMessages(message.conversationId)
          .find(row => row.messageId === message.messageId);
        if (existing && (existing.senderId !== message.callerUserId ||
            existing.content !== message.content || existing.replyToMessageId !== message.replyToMessageId ||
            (accepted && existing.seqNumber !== 0n && existing.seqNumber !== ack.assignedSeq))) return;
        const settlement = await storage.settleSharedOutbox(item.clientMessageId);
        if (!current()) return;
        if (!settlement.removed) {
          // The durable image still retains this exact command. Keep the
          // optimistic row and pause; reconcile the same receipt on retry.
          this.reportOutboxDurability(false);
          return;
        }
        unsettledHead = false;
        // After a matching receipt, never downgrade a more authoritative
        // delivery/read or committed record because a later rejection arrived.
        if (!existing || existing.status === MessageDeliveryStatus.PENDING_OUTBOX ||
            (accepted && existing.status === MessageDeliveryStatus.FAILED)) {
          storage.saveMessage({
            messageId: message.messageId,
            conversationId: message.conversationId,
            senderId: message.callerUserId,
            seqNumber: accepted ? ack.assignedSeq : 0n,
            content: message.content,
            ...(message.replyToMessageId === undefined ? {} : {replyToMessageId: message.replyToMessageId}),
            timestamp: item.createdAt,
            status: accepted ? MessageDeliveryStatus.COMMITTED : MessageDeliveryStatus.FAILED,
          });
        }
        this.reportOutboxDurability(settlement.durable);
        if (current()) this.emit('outboxSettled', message.conversationId);
      }
      });
      } while (current() && !unsettledHead && this.drainRequestedGeneration === generation);
    } catch {
      // Transport loss, malformed response and failed acknowledgement leave the queue intact.
    } finally {
      // A new send may append to the FIFO, but it cannot retry an ambiguous
      // head on this authenticated connection. Only fresh authentication can
      // reconcile it. An old response must not block a newer account scope.
      if (unsettledHead && generation === this.authGeneration && storage === this.activeStorage) {
        this.blockedDrainGeneration = generation;
      }
      if (this.drainRequestedGeneration === generation) this.drainRequestedGeneration = null;
      if (this.drainingGeneration === generation) {
        this.drainingGeneration = null;
        this.drainPromise = null;
      }
    }
  }

  private nextCorrelationId(): bigint {
    return this.correlationSeq++;
  }

  private failPendingRequests(err: Error): void {
    for (const { reject, timer } of this.pendingRequests.values()) {
      clearTimeout(timer);
      reject(err);
    }
    this.pendingRequests.clear();
    for (const request of this.selectedRefreshes.values()) {
      clearTimeout(request.timer);
      request.reject(err);
    }
    this.selectedRefreshes.clear();
    for(const request of this.selectedContentRefreshes.values()){
      clearTimeout(request.timer);
      request.reject(err);
    }
    this.selectedContentRefreshes.clear();
  }

  private ensureAuth(): void {
    if (!this.authenticatedUserId) {
      throw new Error('Client is not authenticated');
    }
  }

  private randomUUID(): string {
    return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, c => {
      const r = (Math.random() * 16) | 0;
      const v = c === 'x' ? r : (r & 0x3) | 0x8;
      return v.toString(16);
    });
  }

  public close(): void {
    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = null;
    }
    this.transport.close();
  }
}
