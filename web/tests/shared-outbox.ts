import { VibeClientStorage, type OutboxItem, CommandType, encodeCommand,
  encodeSendMessageCommand } from '@vibe/sdk';

const prefix = 'vibe-shared-browser-fixture:';
const storage = new VibeClientStorage(prefix, 'reader');
const conversation = '00000000-0000-4000-8000-000000000002';
let active = false;
let release: (()=>void) | undefined;

function item(id: string): OutboxItem {
  const body = encodeSendMessageCommand({
    commandId: 'ffffffff-ffff-4fff-8fff-ffffffffffff', timestamp: 9n,
    callerUserId: 'reader', callerDeviceId: 'fixture-device', clientMessageId: id,
    messageId: '00000000-0000-4000-8000-000000000003',
    conversationId: conversation, content: id,
  });
  return {clientMessageId:id, commandType:CommandType.SEND_MESSAGE, conversationId,
    payload:encodeCommand({commandType:CommandType.SEND_MESSAGE,clientMessageId:id,conversationId,body}),
    createdAt:123,retryCount:0};
}
Object.assign(window, {
  fixtureSharedEnqueue: (id:string)=>storage.enqueueSharedOutbox(item(id)),
  fixtureSharedPending: async()=>{await storage.refreshSharedOutbox();return storage.getPendingOutbox().map(x=>x.clientMessageId);},
  fixtureSharedSettle: (id:string)=>storage.settleSharedOutbox(id),
  fixtureDrainStart: () => {void storage.withSharedDrain(async()=>{active=true;await new Promise<void>(done=>{release=done;});active=false;});},
  fixtureDrainActive: ()=>active,
  fixtureDrainRelease: ()=>release?.(),
  fixtureWithoutLocks: async()=>{
    Object.defineProperty(navigator,'locks',{value:undefined,configurable:true});
    const unsupported=new VibeClientStorage(prefix,'reader');
    return {durable:await unsupported.enqueueSharedOutbox(item('memory-only')), ids:unsupported.getPendingOutbox().map(x=>x.clientMessageId)};
  },
});
