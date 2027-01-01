import React, { useState, useEffect, useRef } from 'react';
import { ClientErrorCode, StoredConversation, VibeClient } from '@vibe/sdk';
import { AuthModal } from './components/AuthModal';
import { ChatSidebar } from './components/ChatSidebar';
import { ChatThread } from './components/ChatThread';
import { ChatDetailsSidebar } from './components/ChatDetailsSidebar';
import { OperationalInspector } from './components/OperationalInspector';

interface RawFrameLog {
  id: string;
  time: string;
  dir: 'TX' | 'RX';
  type: string;
  correlationId: string;
  size: number;
  summary: string;
}

export const App: React.FC = () => {
  const [client, setClient] = useState<VibeClient | null>(null);
  const [currentUser, setCurrentUser] = useState<string | null>(null);
  const [activeTab, setActiveTab] = useState<'messenger' | 'inspector'>('messenger');

  const [conversations, setConversations] = useState<StoredConversation[]>([]);
  const [selectedConv, setSelectedConv] = useState<StoredConversation | null>(null);
  const [rawFrames, setRawFrames] = useState<RawFrameLog[]>([]);
  const [sidebarOpen, setSidebarOpen] = useState(true);
  const [connection, setConnection] = useState({connected:false, authenticated:false, canReauthenticate:false});
  const [outbox, setOutbox] = useState({durable:false, pending:0});
  const [checkingStorage, setCheckingStorage] = useState(false);
  const [storageError, setStorageError] = useState(false);
  const [reauthPassword,setReauthPassword]=useState('');
  const [reauthBusy,setReauthBusy]=useState(false);
  const [reauthFailed,setReauthFailed]=useState(false);
  const currentClient = useRef<VibeClient | null>(null);

  const readOutbox = (c:VibeClient) => ({
    durable:c.storage.outboxDurable, pending:c.storage.pendingOutboxCount,
  });

  const handleAuthSuccess = (c: VibeClient, username: string) => {
    currentClient.current=c;
    setClient(c);
    setCurrentUser(username);
    setConnection({connected:c.isTransportOpen, authenticated:c.isSessionAuthenticated,canReauthenticate:c.canReauthenticate});
    setOutbox(readOutbox(c));
    setCheckingStorage(false);
    setStorageError(false);
    setReauthPassword('');setReauthBusy(false);setReauthFailed(false);
    refreshConversations(c);
  };

  const refreshConversations = (c = client) => {
    if (c) {
      const list = c.storage.getAllConversations();
      setConversations([...list]);
    }
  };

  useEffect(() => {
    if (!client) return;
    const c=client;
    const isCurrent=()=>currentClient.current===c;
    const refreshOutbox=()=>{
      if (isCurrent())setOutbox(readOutbox(c));
    };
    const off=[
      c.on('rawFrame', (dir,type,correlationId,size,summary)=>{
        if(!isCurrent())return;
        const now=new Date();
        const timeStr=`${now.toTimeString().split(' ')[0]}.${now.getMilliseconds().toString().padStart(3,'0')}`;
        const entry:RawFrameLog={
          id:Math.random().toString(36).substring(2,9),time:timeStr,
          dir,type,correlationId,size,summary,
        };
        setRawFrames(prev=>[entry,...prev.slice(0,400)]);
      }),
      c.on('message',()=>{if(isCurrent())refreshConversations(c);}),
      c.on('stateChange',state=>{
        if(isCurrent())setConnection({connected:state==='OPEN', authenticated:state==='OPEN'&&c.isSessionAuthenticated,canReauthenticate:state==='OPEN'&&c.canReauthenticate});
      }),
      c.on('authenticationRequired',()=>{
        if(isCurrent())setConnection({connected:c.isTransportOpen,authenticated:false,canReauthenticate:c.canReauthenticate});
      }),
      c.on('authenticated',()=>{
        if(isCurrent())setReauthFailed(false);
        if(isCurrent())setConnection({connected:c.isTransportOpen,authenticated:c.isSessionAuthenticated,canReauthenticate:c.canReauthenticate});
        refreshOutbox();
      }),
      c.on('outboxQueued',refreshOutbox),
      c.on('outboxSettled',refreshOutbox),
      c.on('outboxDurability',refreshOutbox),
      c.on('error',code=>{if(code===ClientErrorCode.OUTBOX_STORAGE_UNAVAILABLE)refreshOutbox();}),
    ];
    refreshOutbox(); // Catch a receipt between authentication and subscription.
    setConnection({connected:c.isTransportOpen, authenticated:c.isSessionAuthenticated,canReauthenticate:c.canReauthenticate});
    return ()=>off.forEach(unsubscribe=>unsubscribe());
  },[client]);

  const retryStorage=async()=>{
    const c=client;
    if(!c || checkingStorage)return;
    setCheckingStorage(true);
    setStorageError(false);
    try{
      await c.retryOutboxStorage();
    }catch{
      if(currentClient.current===c)setStorageError(true);
    }finally{
      if(currentClient.current===c){
        setOutbox(readOutbox(c));
        setCheckingStorage(false);
      }
    }
  };

  const submitReauthentication=async(e:React.FormEvent)=>{
    e.preventDefault();
    const c=client,password=reauthPassword;
    if(!c || reauthBusy || !password)return;
    setReauthPassword('');
    setReauthBusy(true);setReauthFailed(false);
    try{
      const ok=await c.reauthenticate(password);
      if(currentClient.current===c)setReauthFailed(!ok);
    }finally{
      if(currentClient.current===c){
        setConnection({connected:c.isTransportOpen,authenticated:c.isSessionAuthenticated,canReauthenticate:c.canReauthenticate});
        setReauthBusy(false);
      }
    }
  };

  if (!client || !currentUser) {
    return <AuthModal onSuccess={handleAuthSuccess} />;
  }

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100vh', width: '100vw' }}>
      {/* Top Navigation Bar */}
      <header style={{
        height: 48, background: 'var(--bg-primary)', borderBottom: '1px solid var(--border-color)',
        display: 'flex', alignItems: 'center', justifyContent: 'space-between', padding: '0 16px'
      }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 20 }}>
          <span style={{ fontWeight: 800, color: 'var(--accent-primary)', fontSize: 16 }}>⚡ VIBE</span>
          <nav style={{ display: 'flex', gap: 6 }}>
            <button
              onClick={() => setActiveTab('messenger')}
              style={{
                background: activeTab === 'messenger' ? 'var(--bg-tertiary)' : 'transparent',
                color: activeTab === 'messenger' ? '#fff' : 'var(--text-secondary)',
                padding: '4px 12px', fontSize: 13
              }}
            >
              💬 Messenger
            </button>
            <button
              onClick={() => setActiveTab('inspector')}
              style={{
                background: activeTab === 'inspector' ? 'var(--bg-tertiary)' : 'transparent',
                color: activeTab === 'inspector' ? '#fff' : 'var(--text-secondary)',
                padding: '4px 12px', fontSize: 13
              }}
            >
              🛠️ Operational Inspector
            </button>
          </nav>
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: 12, fontSize: 12 }}>
          <span style={{ color: 'var(--text-secondary)' }}>
            Signed in as <b style={{ color: 'var(--text-primary)' }}>@{currentUser}</b>
          </span>
          <span style={{ color: connection.connected && connection.authenticated ? 'var(--status-success)' : 'var(--status-warning)', fontWeight: 600 }}>
            ● {connection.connected ? (connection.authenticated ? 'Connected' : 'Connection open · sign-in required') : 'Offline'}
          </span>
          <span role="status" aria-label="Outbox status" style={{color:outbox.durable?'var(--text-secondary)':'var(--status-warning)'}}>
            {outbox.pending} pending · {outbox.durable ? (outbox.pending ? 'saved on this device' : 'storage available') : 'reload protection unavailable'}
          </span>
        </div>
      </header>

      {/* Offline Alert Banner */}
      {(!connection.connected || !connection.authenticated) && (
        <div style={{
          background: 'rgba(245, 158, 11, 0.15)', borderBottom: '1px solid var(--status-warning)',
          padding: '6px 16px', fontSize: 12, color: 'var(--status-warning)',
          display: 'flex', alignItems: 'center', gap: 8
        }}>
          <span>⚡</span>
          <span>Using the local queue. Pending messages are not confirmed; delivery requires an authenticated connection.</span>
        </div>
      )}

      {connection.connected && !connection.authenticated && connection.canReauthenticate && (
        <form onSubmit={submitReauthentication} aria-label="Resume existing account" style={{
          padding:'8px 16px',background:'var(--bg-secondary)',display:'flex',gap:8,alignItems:'center',flexWrap:'wrap'
        }}>
          <label htmlFor="resume-password">Sign in again as @{currentUser} to resume this queue.</label>
          <input id="resume-password" type="password" autoComplete="current-password"
            value={reauthPassword} onChange={e=>setReauthPassword(e.target.value)} required
            style={{maxWidth:220}} />
          <button className="btn-primary" type="submit" disabled={reauthBusy || !reauthPassword}>
            {reauthBusy?'Authenticating…':'Resume session'}
          </button>
          {reauthFailed && <span role="alert">Authentication failed. The local queue is unchanged.</span>}
        </form>
      )}

      {!outbox.durable && (
        <div role="alert" aria-label="Outbox reload protection unavailable" style={{
          background:'rgba(245, 158, 11, 0.15)',borderBottom:'1px solid var(--status-warning)',
          padding:'8px 16px',fontSize:13,color:'var(--text-primary)',display:'flex',
          alignItems:'center',justifyContent:'space-between',gap:12,flexWrap:'wrap'
        }}>
          <div>
            <strong>Outbox reload protection unavailable.</strong>{' '}
            Keep this tab open; some pending messages may be lost if you reload or close it.
            {storageError && ' Storage could not be checked.'}
          </div>
          <button type="button" className="btn-secondary" onClick={retryStorage} disabled={checkingStorage}>
            {checkingStorage?'Checking storage…':'Retry storage'}
          </button>
        </div>
      )}

      {/* Main Content Area: 3-column layout */}
      <div style={{ flex: 1, display: 'flex', overflow: 'hidden' }}>
        {activeTab === 'messenger' ? (
          <>
            {/* Column 1: Conversations List */}
            <ChatSidebar
              client={client}
              conversations={conversations}
              activeConvId={selectedConv?.conversationId || null}
              onSelect={setSelectedConv}
              onRefresh={() => refreshConversations(client)}
            />

            {/* Column 2: Message Stream */}
            <ChatThread
              client={client}
              conversation={selectedConv}
              currentUserId={currentUser}
              sidebarOpen={sidebarOpen}
              onToggleSidebar={() => setSidebarOpen(!sidebarOpen)}
            />

            {/* Column 3: Context Details Sidebar */}
            {sidebarOpen && (
              <ChatDetailsSidebar
                client={client}
                conversation={selectedConv}
                currentUserId={currentUser}
                onClose={() => setSidebarOpen(false)}
                onLeave={() => {
                  setSelectedConv(null);
                  refreshConversations(client);
                }}
              />
            )}
          </>
        ) : (
          <OperationalInspector
            client={client}
            rawFrames={rawFrames}
            onClearLogs={() => setRawFrames([])}
          />
        )}
      </div>
    </div>
  );
};
