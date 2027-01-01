import React from 'react';
import { createRoot } from 'react-dom/client';
import { ConversationType, MessageDeliveryStatus, VibeClient, type VibeEventMap } from '@vibe/sdk';
import { App } from '../src/App';

let signedIn: VibeClient | undefined;
VibeClient.prototype.connect = function () {};
VibeClient.prototype.login = async function () {
  signedIn = this;
  for (const [conversationId, title] of [['one', 'Example room'], ['two', 'Second room']]) {
    this.storage.saveConversation({
      conversationId, title, type: ConversationType.GROUP, createdAt: 0, lastSeq: 0n, unreadCount: 0,
    });
  }
  return { status: 0, userId: 'reader', token: 'fixture', errorMessage: '' } as Awaited<ReturnType<VibeClient['login']>>;
};

let seq = 0n;
Object.assign(window, {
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
    signedIn.emit('outboxSettled' as never, conversationId as never);
  },
  fixtureReceive(conversationId: string, content: string) {
    if (!signedIn) throw new Error('Fixture has not authenticated');
    seq += 1n;
    const eventId = 'message-' + seq;
    signedIn.storage.saveMessage({
      messageId: eventId, conversationId, senderId: 'friend', seqNumber: seq, content,
      timestamp: 1750000000000, status: MessageDeliveryStatus.DELIVERED,
    });
    // The real SDK also stores the message before announcing it.
    const event = { eventId, conversationId, senderUserId: 'friend', seqNumber: seq };
    signedIn.emit('message', event as Parameters<VibeEventMap['message']>[0], content);
  },
});
createRoot(document.getElementById('root')!).render(<App />);
