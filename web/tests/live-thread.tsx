import React from 'react';
import { createRoot } from 'react-dom/client';
import { ConversationType, MessageDeliveryStatus, VibeClient, type VibeEventMap, Frame, FrameType, BufferUtil, decodeQueuedSend, VibeClientStorage } from '@vibe/sdk';
import { App } from '../src/App';

let signedIn: VibeClient | undefined;
let held: { frame: Frame; resolve: (reply: Frame) => void } | undefined;
let transportOpen=true;
let quotaFailure=false;
let releaseMutation: (()=>void) | undefined;
const prefix='vibe-live-thread-fixture:';
const originalSet=Storage.prototype.setItem;
Storage.prototype.setItem=function(key,value){
  if(quotaFailure && key===prefix+'outbox-v1')throw new DOMException('fixture quota','QuotaExceededError');
  return originalSet.call(this,key,value);
};
if(new URLSearchParams(location.search).get('durability')==='unsupported') {
  Object.defineProperty(navigator,'locks',{value:undefined,configurable:true});
}
let initialMode=new URLSearchParams(location.search).get('handshake')??'immediate';
let initialHandshake:{frame:Frame;resolve:(reply:Frame)=>void}|undefined;
let initialLoginCalls=0,initialRegisterCalls=0,initialClosed=0;
const initialEndpoints:string[]=[];
VibeClient.prototype.connect = function () {
  initialEndpoints.push(this.config.wsUrl);
  const client=this;
  transportOpen=true;
  Object.assign(this,{
    transport:{isOpen:()=>transportOpen,send:()=>true,close(){
      transportOpen=false;initialClosed++;
      (client as unknown as {handleStateChange(state:string):void}).handleStateChange('CLOSED');
    }},
    send(frame:Frame){
      if(frame.header.type!==FrameType.HANDSHAKE)throw new Error('Unexpected initial fixture request');
      if(initialMode==='held')return new Promise<Frame>(resolve=>{initialHandshake={frame,resolve};});
      return Promise.resolve(Frame.create(FrameType.HANDSHAKE_ACK,frame.header.correlationId,new Uint8Array()));
    }
  });
  // Exercise the actual SDK handshake, not a synthetic 600 ms clock.
  (this as unknown as {handleStateChange(state:string):void}).handleStateChange('OPEN');
};
VibeClient.prototype.register=async function(username,password){
  initialRegisterCalls++;
  return this.login(username,password);
};
VibeClient.prototype.login = async function () {
  initialLoginCalls++;
  signedIn = this;
  // Local authentication fixture; actual SDK send/outbox with a deferred result.
  Object.assign(this, {
    authenticatedUserId: 'reader', authReady: true, sessionUsername:'reader', sessionToken:'fixture-initial',
    activeStorage: new VibeClientStorage(prefix,'reader'),
    transport: { isOpen: () => transportOpen, send: () => true },
    send(frame: Frame) {
      if(frame.header.type===FrameType.AUTHENTICATE){
        const user='reader', token='fixture-resumed';
        const buf=new ArrayBuffer(1+BufferUtil.stringByteLength(user)+BufferUtil.stringByteLength(token)+8+2+2);
        const v=new DataView(buf);let at=BufferUtil.writeString(v,1,user);
        at=BufferUtil.writeString(v,at,token);v.setBigInt64(at,123n,false);
        BufferUtil.writeString(v,at+10,'');
        return Promise.resolve(Frame.create(FrameType.AUTH_RESULT,frame.header.correlationId,new Uint8Array(buf)));
      }
      return new Promise<Frame>(resolve=>{held={frame,resolve};});
    },
  });
  for (const [conversationId, title] of [['one', 'Example room'], ['two', 'Second room'], ['00000000-0000-4000-8000-000000000002','Actual room']]) {
    this.storage.saveConversation({
      conversationId, title, type: ConversationType.GROUP, createdAt: 0, lastSeq: 0n, unreadCount: 0,
    });
  }
  return { status: 0, userId: 'reader', token: 'fixture', errorMessage: '' } as Awaited<ReturnType<VibeClient['login']>>;
};

let seq = 0n;
Object.assign(window, {
  fixtureInitialEndpoints(){return [...initialEndpoints];},
  fixtureInitialCounts(){return {login:initialLoginCalls,register:initialRegisterCalls,closed:initialClosed};},
  fixtureInitialPending(){return !!initialHandshake;},
  fixtureCompleteInitial(valid:boolean){
    if(!initialHandshake)throw new Error('No held handshake');
    const {frame,resolve}=initialHandshake;initialHandshake=undefined;
    resolve(Frame.create(valid?FrameType.HANDSHAKE_ACK:FrameType.ERROR,
      frame.header.correlationId,new Uint8Array()));
  },
  fixtureImmediateInitial(){initialMode='immediate';},
  fixtureOffline() {
    if(!signedIn)throw new Error('Fixture has not authenticated');
    transportOpen=false;
    Object.assign(signedIn,{authReady:false});
    signedIn.emit('stateChange','CLOSED');
  },
  fixtureQuota(fail:boolean){quotaFailure=fail;},
  async fixtureFillOutbox(){
    if(!signedIn)throw new Error('Fixture has not authenticated');
    transportOpen=false;
    Object.assign(signedIn,{authReady:false});
    signedIn.emit('stateChange','CLOSED');
    const room='00000000-0000-4000-8000-000000000002';
    for(let i=0;i<128;i++)await signedIn.sendMessage(room,'queued '+i);
    return signedIn.storage.pendingOutboxCount;
  },
  fixtureReconnectRequiresPassword(){
    if(!signedIn)throw new Error('Fixture has not authenticated');
    transportOpen=true;
    const generation=(signedIn as unknown as {authGeneration:number}).authGeneration;
    Object.assign(signedIn,{authReady:false,sessionToken:null,handshakeGeneration:generation});
    signedIn.emit('stateChange','OPEN');
    signedIn.emit('authenticationRequired');
  },
  fixtureHoldMutation(){
    return new Promise<void>(resolve => {
      void navigator.locks.request('vibe:'+prefix+':outbox:mutation', ()=>
        new Promise<void>(release=>{releaseMutation=release;resolve();}));
    });
  },
  fixtureReleaseMutation(){
    if(!releaseMutation)throw new Error('No held mutation');
    const release=releaseMutation;releaseMutation=undefined;release();
  },
  fixtureHasPendingSend(){return !!held;},
  fixtureReloadPending(){return new VibeClientStorage(prefix,'reader').getPendingOutbox().length;},
  fixturePendingReply(){const row = new VibeClientStorage(prefix,'reader').getPendingOutbox()[0];return row ? decodeQueuedSend(row,'reader').replyToMessageId : null;},
  fixtureFinishSend() {
    if (!held) throw new Error('No pending transport response');
    const { frame, resolve } = held;
    held=undefined;
    const view=new DataView(frame.payload.buffer,frame.payload.byteOffset,frame.payload.byteLength);
    const outer=BufferUtil.readString(view,2);
    const conv=BufferUtil.readUUID(view,outer.nextOffset);
    const queued=decodeQueuedSend({clientMessageId:outer.value,
      commandType:view.getUint16(0,false),conversationId:conv.value,payload:frame.payload,
      createdAt:0,retryCount:0},'reader');
    const identity=new TextEncoder().encode(queued.messageId);
    const reply=new Uint8Array(23+identity.length);
    const rv=new DataView(reply.buffer);
    rv.setBigInt64(1,43n,false);
    rv.setUint32(19,identity.length,false);
    reply.set(identity,23);
    resolve(Frame.create(FrameType.COMMAND_RESULT,frame.header.correlationId,reply));
  },
  fixtureQueue(conversationId: string, messageId: string, content: string) {
    if (!signedIn) throw new Error('Fixture has not authenticated');
    signedIn.storage.saveMessage({
      messageId, conversationId, senderId: 'reader', seqNumber: 0n, content,
      timestamp: 1750000000000, status: MessageDeliveryStatus.PENDING_OUTBOX,
    });
    // Seed a visible optimistic message; receipt below emits no network event.
    const event = {eventId: messageId, conversationId, senderId: 'reader', seqNumber: 0n};
    signedIn.emit('message', event as Parameters<VibeEventMap['message']>[0], content);
  },
  fixtureSettle(conversationId: string, messageId: string, rejected: boolean) {
    if (!signedIn) throw new Error('Fixture has not authenticated');
    const row = signedIn.storage.getMessages(conversationId).find(m=>m.messageId===messageId);
    if (!row) throw new Error('Pending fixture row absent');
    signedIn.storage.saveMessage({...row, seqNumber: rejected?0n:42n,
      status: rejected?MessageDeliveryStatus.FAILED:MessageDeliveryStatus.COMMITTED});
    signedIn.emit('outboxSettled', conversationId);
  },
  fixtureReceive(conversationId: string, content: string) {
    if (!signedIn) throw new Error('Fixture has not authenticated');
    seq += 1n;
    const eventId = '00000000-0000-4000-8000-' + seq.toString(16).padStart(12,'0');
    signedIn.storage.saveMessage({
      messageId: eventId, conversationId, senderId: 'friend', seqNumber: seq, content,
      timestamp: 1750000000000, status: MessageDeliveryStatus.DELIVERED,
    });
    // The real SDK also stores the message before announcing it.
    const event = { eventId, conversationId, senderUserId: 'friend', seqNumber: seq };
    signedIn.emit('message', event as Parameters<VibeEventMap['message']>[0], content);
    return eventId;
  },
});
createRoot(document.getElementById('root')!).render(<App />);
