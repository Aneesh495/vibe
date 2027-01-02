import React, { useState, useEffect, useRef, useLayoutEffect } from 'react';
import { MessageDeliveryStatus, StoredConversation, StoredMessage, VibeClient } from '@vibe/sdk';

interface ChatThreadProps {
  client: VibeClient;
  conversation: StoredConversation | null;
  currentUserId: string;
  sidebarOpen?: boolean;
  onToggleSidebar?: () => void;
}

interface StagedReply {
  messageId: string;
  senderId: string;
  content: string;
}

interface ComposerDraft {
  text: string;
  revision: number;
  sending: boolean;
  error: string | null;
  rejectedText: string | null;
  reply: StagedReply | null;
  rejectedReply: StagedReply | null;
  reactionPending: Set<string>;
  reactionError: string | null;
}
const newDraft = (): ComposerDraft => ({
  text: '', revision: 0, sending: false, error: null, rejectedText: null, reply: null, rejectedReply: null,
  reactionPending: new Set(), reactionError: null,
});


const reconcileReplyDraft=(draft: ComposerDraft, target: StoredMessage) => {
  const update=(reply: StagedReply|null): StagedReply|null=>{
    if (reply?.messageId!==target.messageId) return reply;
    return target.deleted?null:{...reply,content:target.content.length>30?target.content.slice(0,27)+'...':target.content};
  };
  if (draft.reply?.messageId===target.messageId && target.deleted) {
    draft.error='Reply target was deleted. Your draft text is unchanged.';
    draft.revision++;
  }
  draft.reply=update(draft.reply);
  draft.rejectedReply=update(draft.rejectedReply);
};

const QUICK_EMOJIS = ['👍', '❤️', '😂', '🎉', '🔥', '🚀'];

export const ChatThread: React.FC<ChatThreadProps> = ({
  client,
  conversation,
  currentUserId,
  sidebarOpen = true,
  onToggleSidebar,
}) => {
  const [messages, setMessages] = useState<StoredMessage[]>([]);
  const [input, setInput] = useState('');
  const [sending, setSending] = useState(false);
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [rejectedText, setRejectedText] = useState<string | null>(null);
  const [rejectedReply, setRejectedReply] = useState<StagedReply | null>(null);
  const [stagedReply, setStagedReply] = useState<StagedReply | null>(null);
  const [stagedAttachment, setStagedAttachment] = useState<{ name: string; size: number } | null>(null);
  const [showEmojiPicker, setShowEmojiPicker] = useState(false);
  const [isDragging, setIsDragging] = useState(false);
  const [reactionPending, setReactionPending] = useState<Set<string>>(new Set());
  const [reactionError, setReactionError] = useState<string | null>(null);
  const [reactionOnline, setReactionOnline] = useState(client.isTransportOpen && client.isSessionAuthenticated);

  const bottomRef = useRef<HTMLDivElement>(null);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const draftStore = useRef({client, currentUserId, entries: new Map<string, ComposerDraft>()});
  const scope = useRef({client, conversationId: conversation?.conversationId, currentUserId,
    draft: null as ComposerDraft | null});
  const renderDraft = (draft: ComposerDraft | null) => {
    setInput(draft?.text ?? '');
    setSending(draft?.sending ?? false);
    setSubmitError(draft?.error ?? null);
    setRejectedText(draft?.rejectedText ?? null);
    setStagedReply(draft?.reply ?? null);
    setRejectedReply(draft?.rejectedReply ?? null);
    setReactionPending(new Set(draft?.reactionPending));
    setReactionError(draft?.reactionError ?? null);
  };
  const editDraft = (text: string) => {
    const draft = scope.current.draft;
    if (!draft) return;
    draft.text = text;
    draft.revision++;
    renderDraft(draft);
  };
  const editReply = (reply: StagedReply | null) => {
    const draft = scope.current.draft;
    if (!draft) return;
    draft.reply = reply;
    draft.revision++;
    renderDraft(draft);
  };
  const restoreRejectedDraft = () => {
    const draft = scope.current.draft;
    if (!draft || draft.rejectedText === null) return;
    draft.text = draft.rejectedText;
    draft.reply = draft.rejectedReply;
    draft.revision++;
    renderDraft(draft);
  };
  const canReply = (msg: StoredMessage) => !msg.deleted && msg.seqNumber > 0n &&
    (msg.status === MessageDeliveryStatus.COMMITTED || msg.status === MessageDeliveryStatus.DELIVERED || msg.status === MessageDeliveryStatus.READ) &&
    /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(msg.messageId);
  const reactionKey = (messageId: string, emoji: string) => JSON.stringify([messageId, emoji]);
  const canReact = (msg: StoredMessage) => reactionOnline && canReply(msg) && !msg.reactionsUnavailable &&
    !!conversation && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(conversation.conversationId);
  useLayoutEffect(() => {
    const refresh = () => setReactionOnline(client.isTransportOpen && client.isSessionAuthenticated);
    refresh();
    const offState = client.on('stateChange', refresh);
    const offAuth = client.on('authenticated', refresh);
    const offRequired = client.on('authenticationRequired', refresh);
    return () => {offState(); offAuth(); offRequired();};
  }, [client, currentUserId]);
  useLayoutEffect(() => {
    if (draftStore.current.client !== client || draftStore.current.currentUserId !== currentUserId) {
      draftStore.current = {client, currentUserId, entries: new Map()};
    }
    const conversationId = conversation?.conversationId;
    let draft = conversationId ? draftStore.current.entries.get(conversationId) : undefined;
    if (conversationId && !draft) {
      draft = newDraft();
      draftStore.current.entries.set(conversationId, draft);
    }
    if (draft&&conversationId) {
      const ids=new Set([draft.reply?.messageId,draft.rejectedReply?.messageId]);
      for (const row of client.storage.getMessages(conversationId))
        if (ids.has(row.messageId)) reconcileReplyDraft(draft,row);
    }
    scope.current = {client, conversationId, currentUserId, draft: draft ?? null};
    renderDraft(draft ?? null);
  }, [client, conversation?.conversationId, currentUserId]);

  const loadMessages = () => {
    if (conversation) {
      const msgs = client.storage.getMessages(conversation.conversationId);
      setMessages([...msgs]);
    } else {
      setMessages([]);
    }
  };

  useLayoutEffect(() => {
    loadMessages();
    setStagedAttachment(null);
    setTimeout(() => {
      bottomRef.current?.scrollIntoView({ behavior: 'smooth' });
    }, 50);
  }, [client, conversation?.conversationId, currentUserId]);

  useLayoutEffect(() => {
    const conversationId = conversation?.conversationId;
    if (!conversationId) return;
    const expectedScope = scope.current;
    const refresh = (eventConversationId: string) => {
      if (eventConversationId === conversationId && scope.current === expectedScope) {
        setMessages([...client.storage.getMessages(conversationId)]);
      }
    };
    const offMessage = client.on('message', event => refresh(event.conversationId));
    const offQueued = client.on('outboxQueued', refresh);
    const offReceipt = client.on('outboxSettled', refresh);
    const offReaction = client.on('reaction', refresh);
    const offReactionState = client.on('reactionStateChanged', refresh);
    const offMutation=client.on('messageMutated',(eventConversationId,messageId)=>{
      if (draftStore.current.client===client && draftStore.current.currentUserId===currentUserId) {
        const draft=draftStore.current.entries.get(eventConversationId);
        const target=client.storage.getMessages(eventConversationId).find(row=>row.messageId===messageId);
        if (draft&&target) {
          reconcileReplyDraft(draft,target);
          if (scope.current.draft===draft) renderDraft(draft);
        }
      }
      refresh(eventConversationId);
    });
    return () => { offMessage(); offQueued(); offReceipt(); offReaction(); offReactionState(); offMutation(); };
  }, [client, conversation?.conversationId, currentUserId]);

  const handleSend = async (e?: React.FormEvent) => {
    if (e) e.preventDefault();
    const draft = scope.current.draft;
    if (!draft || !conversation || draft.sending || !draft.text.trim()) return;
    const raw = draft.text;
    const revision = draft.revision;
    const reply = draft.reply;
    // Attachments are not implemented. The reply must still belong to a
    // committed message in this conversation at submission time.
    if (stagedAttachment || (reply && !client.storage.getMessages(conversation.conversationId)
      .some(msg => msg.messageId === reply.messageId && canReply(msg)))) {
      draft.error = stagedAttachment ? 'Attachments are not supported in this send path. Remove the staged attachment to send.'
        : 'The reply target is no longer available. Choose a committed message or remove the reply.';
      draft.rejectedText = raw;
      draft.rejectedReply = reply;
      renderDraft(draft);
      return;
    }
    draft.sending = true;
    draft.error = null;
    draft.rejectedText = null;
    draft.rejectedReply = null;
    renderDraft(draft);

    try {
      // Acceptance here means a local queue entry exists, not that a
      // remote receipt arrived. Clear only the exact submitted revision.
      await client.sendMessage(conversation.conversationId, raw.trim(), {waitForDrain: false, replyToMessageId: reply?.messageId});
      if (draft.revision === revision) {
        draft.text = '';
        draft.reply = null;
        draft.revision++;
      }
      if (scope.current.draft === draft) loadMessages();
    } catch (err: unknown) {
      draft.error = err instanceof Error && err.message === 'Outbox is full'
        ? 'Outbox is full. Your message was not queued.'
        : 'Your message was not queued. Check the connection or message and try again.';
      draft.rejectedText = raw;
      draft.rejectedReply = reply;
      // Leave any replacement draft alone. The failed text remains
      // available through an explicit restore action.
    } finally {
      draft.sending = false;
      if (scope.current.draft === draft) {
        renderDraft(draft);
        bottomRef.current?.scrollIntoView({ behavior: 'smooth' });
      }
    }
  };

  const handleAddReaction = async (messageId: string, emoji: string) => {
    const draft = scope.current.draft;
    const conversationId = scope.current.conversationId;
    if (!draft || !conversationId || !client.isTransportOpen || !client.isSessionAuthenticated) return;
    const target = client.storage.getMessages(conversationId).find(msg => msg.messageId === messageId);
    if (!target || !canReact(target)) return;
    const key = reactionKey(messageId, emoji);
    if (draft.reactionPending.has(key)) return;
    const users = Object.entries(target.reactions ?? {}).find(([value]) => value === emoji)?.[1] ?? [];
    draft.reactionPending.add(key);
    draft.reactionError = null;
    renderDraft(draft);
    try {
      if (users.includes(currentUserId)) await client.removeReaction(conversationId, messageId, emoji);
      else await client.addReaction(conversationId, messageId, emoji);
    } catch {
      draft.reactionError = 'Reaction was not confirmed. Check the connection and try again.';
    } finally {
      draft.reactionPending.delete(key);
      if (scope.current.draft === draft) {
        renderDraft(draft);
        loadMessages();
      }
    }
  };


  const handleRefreshReactions = async (messageId: string) => {
    const draft=scope.current.draft;
    const conversationId=scope.current.conversationId;
    if (!draft || !conversationId || !client.canRefreshReactions) return;
    const key=JSON.stringify([messageId]);
    if (draft.reactionPending.has(key)) return;
    draft.reactionPending.add(key);
    draft.reactionError=null;
    renderDraft(draft);
    try {
      const status=await client.refreshReactions(conversationId,messageId);
      if (status==='unavailable') draft.reactionError='Current reaction state is unavailable. Showing last-known reactions.';
    } catch {
      draft.reactionError='Reaction refresh was not confirmed. Check the connection and try again.';
    } finally {
      draft.reactionPending.delete(key);
      if (scope.current.draft===draft) {
        renderDraft(draft);
        loadMessages();
      }
    }
  };

  const handleFileDrop = (e: React.DragEvent) => {
    e.preventDefault();
    setIsDragging(false);
    if (e.dataTransfer.files && e.dataTransfer.files.length > 0) {
      const file = e.dataTransfer.files[0];
      setStagedAttachment({ name: file.name, size: file.size });
    }
  };

  const handleFileInputChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    if (e.target.files && e.target.files.length > 0) {
      const file = e.target.files[0];
      setStagedAttachment({ name: file.name, size: file.size });
    }
  };

  if (!conversation) {
    return (
      <div style={{
        flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center',
        color: 'var(--text-muted)', fontSize: 14
      }}>
        Select a conversation from the left to start messaging
      </div>
    );
  }

  return (
    <main
      onDragOver={e => { e.preventDefault(); setIsDragging(true); }}
      onDragLeave={() => setIsDragging(false)}
      onDrop={handleFileDrop}
      style={{
        flex: 1, display: 'flex', flexDirection: 'column', background: 'var(--bg-darkest)',
        position: 'relative'
      }}
    >
      {/* Drag & Drop Overlay */}
      {isDragging && (
        <div style={{
          position: 'absolute', inset: 0, background: 'rgba(99, 102, 241, 0.25)',
          border: '2px dashed var(--accent-primary)', zIndex: 50,
          display: 'flex', alignItems: 'center', justifyContent: 'center',
          color: '#fff', fontSize: 18, fontWeight: 700, pointerEvents: 'none'
        }}>
          Drop attachment to upload
        </div>
      )}

      {/* Header */}
      <div style={{
        padding: '12px 20px', background: 'var(--bg-primary)',
        borderBottom: '1px solid var(--border-color)', display: 'flex',
        alignItems: 'center', justifyContent: 'space-between'
      }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
          <div style={{ fontSize: 24 }}>{conversation.type === 'DIRECT' ? '👤' : '👥'}</div>
          <div>
            <h3 style={{ fontSize: 15, fontWeight: 700 }}>{conversation.title}</h3>
            <span style={{ fontSize: 11, color: 'var(--text-muted)' }}>
              Lane Cursor: #{conversation.lastSeq.toString()} • Monotonic Fanout
            </span>
          </div>
        </div>

        {onToggleSidebar && (
          <button
            onClick={onToggleSidebar}
            className="btn-secondary"
            title="Toggle Details Sidebar"
            style={{ padding: '6px 10px', fontSize: 12 }}
          >
            {sidebarOpen ? '➡️ Details' : '⬅️ Details'}
          </button>
        )}
      </div>

      {/* Message Feed */}
      <div style={{ flex: 1, overflowY: 'auto', padding: '16px 20px', display: 'flex', flexDirection: 'column', gap: 12 }}>
        {messages.map(msg => {
          const isSelf = msg.senderId === currentUserId;
          const parent = msg.replyToMessageId ? messages.find(row => row.messageId === msg.replyToMessageId) : undefined;
          const statusIcon = msg.status === MessageDeliveryStatus.COMMITTED ? '✓'
            : msg.status === MessageDeliveryStatus.DELIVERED ? '✓✓'
            : msg.status === MessageDeliveryStatus.READ ? '✓✓'
            : msg.status === MessageDeliveryStatus.FAILED ? '!'
            : '⏳';

          return (
            <div
              key={msg.messageId}
              style={{
                alignSelf: isSelf ? 'flex-end' : 'flex-start',
                maxWidth: '68%',
                display: 'flex',
                flexDirection: 'column',
                gap: 3,
              }}
            >
              {/* Sender & Seq */}
              <span style={{ fontSize: 10, color: 'var(--text-muted)', alignSelf: isSelf ? 'flex-end' : 'flex-start' }}>
                {isSelf ? 'You' : msg.senderId} • #{msg.seqNumber.toString()}
              </span>

              {/* Message Bubble */}
              <div
                style={{
                  background: isSelf ? 'var(--bg-tertiary)' : 'var(--bg-secondary)',
                  border: '1px solid var(--border-color)',
                  borderRadius: 10,
                  padding: '10px 14px',
                  color: isSelf ? '#fff' : 'var(--text-primary)',
                  fontSize: 13,
                  lineHeight: 1.4,
                  wordBreak: 'break-word',
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 6
                }}
              >
                {/* Reply quote preview if present */}
                {!msg.deleted && msg.replyToMessageId && (
                  <div style={{
                    padding: '4px 8px', background: 'rgba(0,0,0,0.2)',
                    borderLeft: '3px solid var(--accent-primary)',
                    borderRadius: 4, fontSize: 11, color: 'var(--text-secondary)'
                  }}>
                    {parent
                      ? (parent.deleted?'Replying to a deleted message':`Replying to ${parent.senderId}: ${parent.content.slice(0, 100)}`)
                      : 'Replying to previous message'}
                  </div>
                )}

                <div>{msg.content}</div>
                {msg.edited && !msg.deleted && <span style={{fontSize:10,color:'var(--text-muted)'}}>Edited</span>}

                {/* Inline Attachment Preview */}
                {!msg.deleted && msg.attachmentName && (
                  <div style={{
                    display: 'flex', alignItems: 'center', gap: 8,
                    padding: '6px 10px', background: 'rgba(0,0,0,0.15)',
                    borderRadius: 6, fontSize: 12, color: 'var(--status-info)'
                  }}>
                    <span>📎</span>
                    <span style={{ fontWeight: 600 }}>{msg.attachmentName}</span>
                    <span style={{ fontSize: 10, color: 'var(--text-muted)' }}>
                      ({Math.round((msg.attachmentSize || 0) / 1024)} KB)
                    </span>
                  </div>
                )}
              </div>

              {/* Timestamp, Delivery Icon, Reply Button, and Reactions */}
              <div style={{
                display: 'flex', gap: 6, alignItems: 'center', flexWrap: 'wrap',
                justifyContent: isSelf ? 'flex-end' : 'flex-start'
              }}>
                <span style={{ fontSize: 10, color: 'var(--text-muted)' }}>
                  {new Date(msg.timestamp).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}
                </span>
                {isSelf && (
                  <span role="status" aria-label={msg.status} title={msg.status.replace(/_/g, ' ').toLowerCase()} style={{ fontSize: 10, color: msg.status === MessageDeliveryStatus.READ ? 'var(--status-info)' : 'var(--text-muted)' }}>
                    {statusIcon}
                  </span>
                )}

                {/* Reply trigger button */}
                <button
                  disabled={!canReply(msg)}
                  onClick={() => editReply({
                    messageId: msg.messageId,
                    senderId: msg.senderId,
                    content: msg.content.length > 30 ? msg.content.substring(0, 27) + '...' : msg.content
                  })}
                  style={{
                    background: 'transparent', border: 'none', color: 'var(--text-muted)',
                    fontSize: 11, cursor: 'pointer', padding: '0 4px'
                  }}
                  title={canReply(msg) ? 'Reply to message' : 'Reply available after delivery'}
                >
                  ↩ Reply
                </button>

                <button
                  disabled={!reactionOnline || !canReply(msg) || !client.canRefreshReactions ||
                    reactionPending.has(JSON.stringify([msg.messageId]))}
                  aria-busy={reactionPending.has(JSON.stringify([msg.messageId]))}
                  onClick={() => void handleRefreshReactions(msg.messageId)}
                  title={client.canRefreshReactions ? 'Request current reactions' : 'Reaction refresh requires a supported live connection'}
                  aria-label="Refresh reactions"
                  style={{background:'transparent',border:'none',color:'var(--text-muted)',fontSize:11,padding:'0 4px'}}
                >
                  {reactionPending.has(JSON.stringify([msg.messageId])) ? '…' : '↻'}
                </button>

                {/* Quick emoji reaction buttons */}
                {QUICK_EMOJIS.slice(0, 3).map(emoji => (
                  <button
                    key={emoji}
                    disabled={!canReact(msg) || reactionPending.has(reactionKey(msg.messageId, emoji))}
                    aria-pressed={msg.reactions?.[emoji]?.includes(currentUserId) ?? false}
                    title={msg.reactionsUnavailable ? 'Reaction state unavailable' : canReact(msg) ? `React with ${emoji}` : 'Reaction requires a live committed message'}
                    onClick={() => void handleAddReaction(msg.messageId, emoji)}
                    style={{
                      background: 'transparent', border: 'none', fontSize: 11,
                      cursor: 'pointer', padding: '0 2px', opacity: 0.6
                    }}
                  >
                    {emoji}
                  </button>
                ))}
              </div>

              {msg.reactionsUnavailable && (
                <div role="status" aria-label="Reaction state unavailable" style={{ fontSize: 11, color: 'var(--text-muted)', marginTop: 4 }}>
                  Reaction state unavailable. Showing last known reactions; changes are disabled until refreshed.
                </div>
              )}
              {/* Reaction Pills */}
              {msg.reactions && Object.keys(msg.reactions).length > 0 && (
                <div style={{ display: 'flex', gap: 4, flexWrap: 'wrap', marginTop: 2 }}>
                  {Object.entries(msg.reactions).map(([emoji, users]) => (
                    <button
                      key={emoji}
                      disabled={!canReact(msg) || reactionPending.has(reactionKey(msg.messageId, emoji))}
                      aria-pressed={users.includes(currentUserId)}
                      title={`Reaction ${emoji} (${users.length})`}
                      onClick={() => void handleAddReaction(msg.messageId, emoji)}
                      style={{
                        background: users.includes(currentUserId) ? 'rgba(99, 102, 241, 0.25)' : 'var(--bg-secondary)',
                        border: '1px solid ' + (users.includes(currentUserId) ? 'var(--accent-primary)' : 'var(--border-color)'),
                        borderRadius: 12, padding: '1px 6px', fontSize: 11,
                        cursor: 'pointer', display: 'flex', alignItems: 'center', gap: 4
                      }}
                    >
                      <span>{emoji}</span>
                      <span style={{ fontSize: 10, color: 'var(--text-secondary)' }}>{users.length}</span>
                    </button>
                  ))}
                </div>
              )}
            </div>
          );
        })}
        <div ref={bottomRef} />
      </div>

      {reactionError && <div role="alert" aria-label="Reaction not confirmed" style={{
        padding: '6px 16px', color: 'var(--text-primary)', background: 'var(--bg-secondary)', fontSize: 12,
      }}>{reactionError}</div>}

      {/* Input container */}
      <div style={{
        background: 'var(--bg-primary)', borderTop: '1px solid var(--border-color)',
        display: 'flex', flexDirection: 'column'
      }}>
        {/* Staged Reply Banner */}
        {stagedReply && (
          <div style={{
            padding: '6px 16px', background: 'var(--bg-secondary)',
            borderBottom: '1px solid var(--border-color)',
            display: 'flex', justifyContent: 'space-between', alignItems: 'center', fontSize: 12
          }}>
            <span style={{ color: 'var(--text-secondary)' }}>
              Replying to <b style={{ color: 'var(--text-primary)' }}>@{stagedReply.senderId}</b>: "{stagedReply.content}"
            </span>
            <button
              onClick={() => editReply(null)}
              aria-label="Remove staged reply"
              style={{ background: 'transparent', border: 'none', color: 'var(--text-muted)', cursor: 'pointer', fontSize: 13 }}
            >
              ✕
            </button>
          </div>
        )}

        {/* Staged Attachment Banner */}
        {stagedAttachment && (
          <div style={{
            padding: '6px 16px', background: 'var(--bg-secondary)',
            borderBottom: '1px solid var(--border-color)',
            display: 'flex', justifyContent: 'space-between', alignItems: 'center', fontSize: 12
          }}>
            <span style={{ color: 'var(--status-info)' }}>
              📎 Attached: <b>{stagedAttachment.name}</b> ({Math.round(stagedAttachment.size / 1024)} KB)
            </span>
            <button
              onClick={() => setStagedAttachment(null)}
              aria-label="Remove staged attachment"
              style={{ background: 'transparent', border: 'none', color: 'var(--text-muted)', cursor: 'pointer', fontSize: 13 }}
            >
              ✕
            </button>
          </div>
        )}

        {/* Emoji picker drawer */}
        {showEmojiPicker && (
          <div style={{
            padding: '8px 16px', background: 'var(--bg-secondary)',
            borderBottom: '1px solid var(--border-color)', display: 'flex', gap: 8
          }}>
            {QUICK_EMOJIS.map(emoji => (
              <button
                key={emoji}
                onClick={() => {
                  editDraft((scope.current.draft?.text ?? '') + emoji);
                  setShowEmojiPicker(false);
                }}
                style={{
                  background: 'var(--bg-tertiary)', border: 'none', borderRadius: 4,
                  fontSize: 16, padding: '4px 8px', cursor: 'pointer'
                }}
              >
                {emoji}
              </button>
            ))}
          </div>
        )}

        {submitError && (
          <div role="alert" aria-label="Message not queued" style={{
            padding:'8px 16px', fontSize:12, color:'var(--status-danger)',
            display:'flex', alignItems:'center', gap:8, flexWrap:'wrap'
          }}>
            <span>{submitError}</span>
            {rejectedText !== null && (rejectedText !== input || rejectedReply?.messageId !== stagedReply?.messageId) && (
              <button type="button" className="btn-secondary"
                onClick={restoreRejectedDraft}>
                Restore unsent draft
              </button>
            )}
          </div>
        )}

        {/* Input Form */}
        <form onSubmit={handleSend} style={{ padding: '10px 16px', display: 'flex', alignItems: 'center', gap: 8 }}>
          <input
            type="file"
            ref={fileInputRef}
            onChange={handleFileInputChange}
            style={{ display: 'none' }}
          />

          <button
            type="button"
            onClick={() => fileInputRef.current?.click()}
            className="btn-secondary"
            title="Attach File"
            style={{ padding: '6px 10px', fontSize: 14 }}
          >
            📎
          </button>

          <button
            type="button"
            onClick={() => setShowEmojiPicker(!showEmojiPicker)}
            className="btn-secondary"
            title="Emoji Picker"
            style={{ padding: '6px 10px', fontSize: 14 }}
          >
            😀
          </button>

          <input
            value={input}
            onChange={e => editDraft(e.target.value)}
            onKeyDown={e => {
              if (e.key === 'Enter' && !e.shiftKey) {
                e.preventDefault();
                handleSend();
              }
            }}
            placeholder="Type a message (Enter to send)..."
            style={{ flex: 1, fontSize: 13, padding: '8px 12px' }}
          />

          <button type="submit" className="btn-primary" disabled={sending || !input.trim()}>
            {sending ? 'Sending...' : 'Send'}
          </button>
        </form>
      </div>
    </main>
  );
};
