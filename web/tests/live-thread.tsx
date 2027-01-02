import React from 'react';
import { createRoot } from 'react-dom/client';
import { ConversationType, MessageDeliveryStatus, VibeClient, type VibeEventMap, Frame, FrameType, EventType, BufferUtil, decodeQueuedSend, VibeClientStorage } from '@vibe/sdk';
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
const selectedRefreshes:string[]=[];
const selectedReceiptIds=new Map<string,bigint>();
const selectedContentIds=new Map<string,bigint>();
let selectedContentRequests=0;
let selectedContentAcks=0;
function fixtureAck(frame:Frame):Frame {
  const query=new URLSearchParams(location.search);
  const capabilities=(query.get('refresh')==='supported'?0x300:0)|(query.get('content')==='supported'?0x400:0)|(query.get('replay')==='supported'?0x800:0);
  if(!capabilities)return Frame.create(FrameType.HANDSHAKE_ACK,frame.header.correlationId,new Uint8Array());
  const bytes=new Uint8Array(42);
  const view=new DataView(bytes.buffer);
  view.setUint32(0,1,false); view.setUint16(20,16,false); view.setUint32(38,capabilities,false);
  return Frame.create(FrameType.HANDSHAKE_ACK,frame.header.correlationId,bytes);
}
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
      return Promise.resolve(fixtureAck(frame));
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
    transport: { isOpen: () => transportOpen, send(frame:Frame) {
      if(frame.header.type===FrameType.CONTENT_SNAPSHOT_REQUEST){
        const view=new DataView(frame.payload.buffer,frame.payload.byteOffset,frame.payload.byteLength);
        selectedContentIds.set(BufferUtil.readUUID(view,16).value,frame.header.correlationId);
        selectedContentRequests++;
      }
      if(frame.header.type===FrameType.ACKNOWLEDGE)selectedContentAcks++;
      if(frame.header.type===FrameType.SUBSCRIBE && frame.payload.byteLength===46){
        const view=new DataView(frame.payload.buffer,frame.payload.byteOffset,frame.payload.byteLength);
        if(view.getUint16(28,false)===0x8001){
          const parent=BufferUtil.readUUID(view,30).value;
          selectedRefreshes.push(parent);
          selectedReceiptIds.set(parent,frame.header.correlationId);
        }
      }
      return true;
    } },
    send(frame: Frame) {
      if(frame.header.type===FrameType.HANDSHAKE)return Promise.resolve(fixtureAck(frame));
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
  fixtureSelectedRefreshes(){return [...selectedRefreshes];},
  fixtureContentRequests(){return selectedContentRequests;},
  fixtureContentAcks(){return selectedContentAcks;},
  fixtureReconnectContent(){
    if(!signedIn)throw new Error('No client');
    const state=(signedIn as unknown as {handleStateChange(state:string):void}).handleStateChange;
    transportOpen=false;state.call(signedIn,'CLOSED');
    transportOpen=true;state.call(signedIn,'OPEN');
  },
  fixtureContentSnapshot(conversationId:string,messageId:string,content:string|null,version:number,actor='friend'){
    if(!signedIn)throw new Error('No client');
    const row=signedIn.storage.getMessages(conversationId).find(m=>m.messageId===messageId);
    const cid=selectedContentIds.get(messageId);
    if(!row||cid===undefined)throw new Error('No selected parent');
    const value=content??'';
    const buf=new ArrayBuffer(66+BufferUtil.stringByteLength(row.senderId)+BufferUtil.stringByteLength(actor)+
      BufferUtil.stringByteLength(value)+(row.replyToMessageId?16:0));
    const view=new DataView(buf);
    BufferUtil.writeUUID(view,0,conversationId);BufferUtil.writeUUID(view,16,messageId);
    view.setBigInt64(32,row.seqNumber,false);view.setBigInt64(40,BigInt(version),false);
    view.setBigInt64(48,BigInt(version+10),false);view.setBigInt64(56,1234n,false);
    let at=BufferUtil.writeString(view,64,row.senderId);at=BufferUtil.writeString(view,at,actor);
    view.setUint8(at++,row.replyToMessageId?1:0);
    if(row.replyToMessageId)at=BufferUtil.writeUUID(view,at,row.replyToMessageId);
    view.setUint8(at++,content===null?1:0);BufferUtil.writeString(view,at,value);
    (signedIn as unknown as {handleIncomingFrame(frame:Frame):void}).handleIncomingFrame(
      Frame.create(FrameType.CONTENT_SNAPSHOT_RESULT,cid,new Uint8Array(buf)));
  },
  fixtureSelectedTimeout(ms:number){if(!signedIn)throw new Error('No client');signedIn.config.ackTimeoutMs=ms;},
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
  fixturePendingReaction() {
    if (!held) throw new Error('No pending reaction');
    const view=new DataView(held.frame.payload.buffer,held.frame.payload.byteOffset,held.frame.payload.byteLength);
    const type=view.getUint16(0,false);
    const id=BufferUtil.readString(view,2);
    const conv=BufferUtil.readUUID(view,id.nextOffset);
    const inner=BufferUtil.readBytes(view,conv.nextOffset);
    const body=new DataView(inner.value.buffer);
    let at=26;
    for(let i=0;i<3;i++)at=BufferUtil.readString(body,at).nextOffset;
    return {type,conversationId:conv.value,messageId:BufferUtil.readUUID(body,at).value,
      emoji:BufferUtil.readString(body,at+32).value};
  },
  fixtureFinishReaction(accepted:boolean,version:number) {
    if (!held) throw new Error('No pending reaction');
    const {frame,resolve}=held; held=undefined;
    const body=new TextEncoder().encode(accepted?'OK':'denied');
    const bytes=new Uint8Array(23+body.length);
    const view=new DataView(bytes.buffer);
    view.setUint8(0,accepted?0:1);
    view.setBigInt64(1,accepted?BigInt(version):-1n,false);
    view.setUint16(17,accepted?0:0x5005,false);
    view.setUint32(19,body.length,false); bytes.set(body,23);
    resolve(Frame.create(FrameType.COMMAND_RESULT,frame.header.correlationId,bytes));
  },
  fixtureReceiveReaction(conversationId:string,messageId:string,present:boolean,version:number) {
    if (!signedIn) throw new Error('Fixture has not authenticated');
    const emoji='👍',user='friend';
    const inner=new DataView(new ArrayBuffer(16+BufferUtil.stringByteLength(emoji)));
    BufferUtil.writeString(inner,BufferUtil.writeUUID(inner,0,messageId),emoji);
    const body=new Uint8Array(inner.buffer);
    const outer=new DataView(new ArrayBuffer(16+8+16+2+BufferUtil.stringByteLength(user)+8+BufferUtil.bytesLength(body)));
    let at=BufferUtil.writeUUID(outer,0,conversationId);
    outer.setBigInt64(at,BigInt(version),false);at+=8;
    at=BufferUtil.writeUUID(outer,at,'dddddddd-dddd-4ddd-8ddd-dddddddddddd');
    outer.setUint16(at,present?EventType.REACTION_ADDED:EventType.REACTION_REMOVED,false);at+=2;
    at=BufferUtil.writeString(outer,at,user);outer.setBigInt64(at,1234n,false);
    BufferUtil.writeBytes(outer,at+8,body);
    (signedIn as unknown as {handleIncomingFrame(frame:Frame):void}).handleIncomingFrame(
      Frame.create(FrameType.CONVERSATION_EVENT,0n,new Uint8Array(outer.buffer)));
  },
  fixtureReceiveReactionSnapshot(conversationId:string,messageId:string,actors:string[],version:number,unavailable=false,selected=false) {
    if (!signedIn) throw new Error('Fixture has not authenticated');
    const emoji='👍';
    const body=new Uint8Array(19+actors.reduce((n,u)=>n+BufferUtil.stringByteLength(emoji)+BufferUtil.stringByteLength(u),0));
    const view=new DataView(body.buffer);
    let at=BufferUtil.writeUUID(view,0,messageId);view.setUint8(at++,unavailable?1:0);
    view.setUint16(at,actors.length,false);at+=2;
    for(const user of actors){at=BufferUtil.writeString(view,at,emoji);at=BufferUtil.writeString(view,at,user);}
    const outer=new DataView(new ArrayBuffer(16+8+16+2+2+8+BufferUtil.bytesLength(body)));
    at=BufferUtil.writeUUID(outer,0,conversationId);outer.setBigInt64(at,BigInt(version),false);at+=8;
    at=BufferUtil.writeUUID(outer,at,'dddddddd-dddd-4ddd-8ddd-dddddddddddd');
    outer.setUint16(at,EventType.REACTION_SNAPSHOT,false);at+=2;
    at=BufferUtil.writeString(outer,at,'');outer.setBigInt64(at,1234n,false);
    BufferUtil.writeBytes(outer,at+8,body);
    (signedIn as unknown as {handleIncomingFrame(frame:Frame):void}).handleIncomingFrame(
      Frame.create(FrameType.CONVERSATION_EVENT,selected?(selectedReceiptIds.get(messageId)??0n):0n,new Uint8Array(outer.buffer)));
  },

  fixtureReceiveMutation(conversationId:string,messageId:string,content:string|null,version:number,sender='friend'){
    if (!signedIn) throw new Error('Fixture has not authenticated');
    const body=new DataView(new ArrayBuffer(16+(content===null?0:BufferUtil.stringByteLength(content))));
    let at=BufferUtil.writeUUID(body,0,messageId);
    if(content!==null)BufferUtil.writeString(body,at,content);
    const bytes=new Uint8Array(body.buffer);
    const outer=new DataView(new ArrayBuffer(16+8+16+2+BufferUtil.stringByteLength(sender)+8+BufferUtil.bytesLength(bytes)));
    at=BufferUtil.writeUUID(outer,0,conversationId);
    outer.setBigInt64(at,BigInt(version),false);at+=8;
    at=BufferUtil.writeUUID(outer,at,'dddddddd-dddd-4ddd-8ddd-dddddddddddd');
    outer.setUint16(at,content===null?EventType.MESSAGE_DELETED:EventType.MESSAGE_EDITED,false);at+=2;
    at=BufferUtil.writeString(outer,at,sender);outer.setBigInt64(at,1234n,false);
    BufferUtil.writeBytes(outer,at+8,bytes);
    (signedIn as unknown as {handleIncomingFrame(frame:Frame):void}).handleIncomingFrame(
      Frame.create(FrameType.CONVERSATION_EVENT,0n,new Uint8Array(outer.buffer)));
  },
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
  fixtureReplayContent(conversationId:string, content:string|null, version:number){
    if(!signedIn)throw new Error('No authenticated client');
    seq+=1n;
    const parent='00000000-0000-4000-8000-'+seq.toString(16).padStart(12,'0');
    const current=content??'[Message deleted]', actor=content===null?'owner':'friend';
    const snapshot=new ArrayBuffer(66+BufferUtil.stringByteLength('friend')+BufferUtil.stringByteLength(actor)+
      BufferUtil.stringByteLength(content??''));
    const sv=new DataView(snapshot);
    BufferUtil.writeUUID(sv,0,conversationId);BufferUtil.writeUUID(sv,16,parent);
    sv.setBigInt64(32,seq,false);sv.setBigInt64(40,BigInt(version),false);
    sv.setBigInt64(48,BigInt(version+1),false);sv.setBigInt64(56,1234n,false);
    let at=BufferUtil.writeString(sv,64,'friend');at=BufferUtil.writeString(sv,at,actor);
    sv.setUint8(at++,0);sv.setUint8(at++,content===null?1:0);BufferUtil.writeString(sv,at,content??'');
    const payload=new Uint8Array(16+BufferUtil.stringByteLength('replay-'+parent)+BufferUtil.stringByteLength(current)+2+snapshot.byteLength);
    const pv=new DataView(payload.buffer);
    at=BufferUtil.writeUUID(pv,0,parent);at=BufferUtil.writeString(pv,at,'replay-'+parent);
    at=BufferUtil.writeString(pv,at,current);pv.setUint8(at++,0);pv.setUint8(at++,0);
    payload.set(new Uint8Array(snapshot),at);
    const outer=new Uint8Array(16+8+16+2+BufferUtil.stringByteLength('friend')+8+BufferUtil.bytesLength(payload));
    const ov=new DataView(outer.buffer);
    at=BufferUtil.writeUUID(ov,0,conversationId);ov.setBigInt64(at,seq,false);at+=8;
    at=BufferUtil.writeUUID(ov,at,parent);ov.setUint16(at,EventType.MESSAGE_SENT,false);at+=2;
    at=BufferUtil.writeString(ov,at,'friend');ov.setBigInt64(at,1234n,false);
    BufferUtil.writeBytes(ov,at+8,payload);
    (signedIn as unknown as {handleIncomingFrame(frame:Frame):void}).handleIncomingFrame(
      Frame.create(FrameType.CONVERSATION_EVENT,0n,outer));
    return parent;
  },
  fixtureReceive(conversationId: string, content: string, replyToMessageId?:string) {
    if (!signedIn) throw new Error('Fixture has not authenticated');
    seq += 1n;
    const eventId = '00000000-0000-4000-8000-' + seq.toString(16).padStart(12,'0');
    signedIn.storage.saveMessage({
      messageId: eventId, conversationId, senderId: 'friend', seqNumber: seq, content,
      timestamp: 1750000000000, status: MessageDeliveryStatus.DELIVERED,replyToMessageId,
    });
    // The real SDK also stores the message before announcing it.
    const event = { eventId, conversationId, senderUserId: 'friend', seqNumber: seq };
    signedIn.emit('message', event as Parameters<VibeEventMap['message']>[0], content);
    return eventId;
  },
});
createRoot(document.getElementById('root')!).render(<App />);
