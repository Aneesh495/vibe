import React, { useState } from 'react';
import { VibeClient } from '@vibe/sdk';
import { socketEndpoint } from '../lib/socketEndpoint';

interface AuthModalProps {
  onSuccess: (client: VibeClient, username: string) => void;
}

export const AuthModal: React.FC<AuthModalProps> = ({ onSuccess }) => {
  const [isRegister, setIsRegister] = useState(false);
  const securePage = window.location.protocol === 'https:';
  const [host, setHost] = useState(securePage ? '' : window.location.hostname || '127.0.0.1');
  const [port, setPort] = useState(securePage ? '443' : '8080');
  const explicitEndpoint = host.includes('://');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [bio, setBio] = useState('');
  const [status, setStatus] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!username.trim() || !password.trim()) {
      setStatus('Username and password are required');
      return;
    }

    setBusy(true);
    setStatus('Connecting to WebSocket bridge...');

    let client: VibeClient | undefined;
    let adopted = false;
    try {
      const wsUrl = socketEndpoint(host, port, window.location.protocol);
      client = new VibeClient({ wsUrl });
      client.connect();

      // The socket being open is not sufficient: the negotiated protocol
      // must acknowledge this connection before credentials are sent.
      await client.waitForHandshake();

      if (isRegister) {
        setStatus('Registering new user...');
        const res = await client.register(username.trim(), password.trim(), displayName.trim() || username.trim(), bio.trim());
        if (res.status === 0) {
          onSuccess(client, username.trim());
          adopted = true;
        } else {
          setStatus(`Registration rejected: ${res.errorMessage}`);
        }
      } else {
        setStatus('Authenticating...');
        const res = await client.login(username.trim(), password.trim());
        if (res.status === 0) {
          onSuccess(client, username.trim());
          adopted = true;
        } else {
          setStatus(`Login failed: ${res.errorMessage}`);
        }
      }
    } catch (err: unknown) {
      setStatus(`Connection error: ${err instanceof Error ? err.message : 'Unable to connect'}`);
    } finally {
      if (client && !adopted) client.close();
      setBusy(false);
    }
  };

  return (
    <div style={{
      position: 'fixed', inset: 0, background: 'rgba(15, 17, 21, 0.85)',
      backdropFilter: 'blur(8px)', display: 'flex', alignItems: 'center', justifyContent: 'center', zIndex: 100
    }}>
      <div className="card" style={{ width: 400, maxWidth: '90%' }}>
        <div style={{ textAlign: 'center', marginBottom: 20 }}>
          <h1 style={{ fontSize: 28, color: 'var(--accent-primary)', fontWeight: 800 }}>⚡ VIBE</h1>
          <p style={{ fontSize: 12, color: 'var(--text-muted)' }}>Distributed Reactive Messenger</p>
        </div>

        <form onSubmit={handleSubmit} style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div style={{ display: 'grid', gridTemplateColumns: '2fr 1fr', gap: 8 }}>
            <div>
              <label htmlFor="vibe-host" style={{ fontSize: 11, color: 'var(--text-secondary)' }}>Bridge host or WebSocket URL</label>
              <input id="vibe-host" value={host} onChange={e => setHost(e.target.value)} placeholder={securePage ? 'wss://your-bridge/ws' : 'Host or ws:// endpoint'} style={{ width: '100%' }} autoComplete="off" />
            </div>
            <div>
              <label htmlFor="vibe-port" style={{ fontSize: 11, color: 'var(--text-secondary)' }}>Bridge port</label>
              <input id="vibe-port" value={port} onChange={e => setPort(e.target.value)} disabled={explicitEndpoint} inputMode="numeric" style={{ width: '100%' }} />
            </div>
          </div>
          <p style={{fontSize: 11, color: 'var(--text-muted)', margin: 0}}>
            {securePage ? 'Connect to your own TLS-enabled Vibe bridge. This web page does not host the message server.' : 'Use your running local bridge or enter an explicit WebSocket endpoint.'}
          </p>

          <div>
            <label style={{ fontSize: 11, color: 'var(--text-secondary)' }}>Username</label>
            <input value={username} onChange={e => setUsername(e.target.value)} style={{ width: '100%' }} autoFocus />
          </div>

          <div>
            <label style={{ fontSize: 11, color: 'var(--text-secondary)' }}>Password</label>
            <input type="password" value={password} onChange={e => setPassword(e.target.value)} style={{ width: '100%' }} />
          </div>

          {isRegister && (
            <>
              <div>
                <label style={{ fontSize: 11, color: 'var(--text-secondary)' }}>Display Name</label>
                <input value={displayName} onChange={e => setDisplayName(e.target.value)} style={{ width: '100%' }} />
              </div>
              <div>
                <label style={{ fontSize: 11, color: 'var(--text-secondary)' }}>Bio</label>
                <input value={bio} onChange={e => setBio(e.target.value)} style={{ width: '100%' }} />
              </div>
            </>
          )}

          {status && (
            <div role={status.startsWith('Connection error:') ? 'alert' : 'status'} style={{ fontSize: 12, color: status.includes('failed') || status.includes('error') || status.includes('rejected') ? 'var(--status-danger)' : 'var(--status-info)', textAlign: 'center' }}>
              {status}
            </div>
          )}

          <button type="submit" className="btn-primary" disabled={busy} style={{ marginTop: 8, padding: 10 }}>
            {busy ? 'Connecting...' : isRegister ? 'Create Account' : 'Sign In'}
          </button>

          <button
            type="button"
            onClick={() => { setIsRegister(!isRegister); setStatus(null); }}
            style={{ background: 'transparent', color: 'var(--text-muted)', fontSize: 12, marginTop: 4 }}
          >
            {isRegister ? 'Already have an account? Sign in' : "Don't have an account? Sign up"}
          </button>
        </form>
      </div>
    </div>
  );
};
