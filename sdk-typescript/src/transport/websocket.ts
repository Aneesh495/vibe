import { Frame, FrameDecoder, FrameEncoder } from '../protocol/frame.js';

export type FrameHandler = (frame: Frame) => void;
export type StateChangeHandler = (state: 'CONNECTING' | 'OPEN' | 'CLOSING' | 'CLOSED') => void;

export interface TransportMetrics {
  txFrames: number;
  rxFrames: number;
  txBytes: number;
  rxBytes: number;
  connectedAt: number;
}

export class VibeWebSocketTransport {
  private ws: WebSocket | null = null;
  private generation = 0;
  private startingGeneration: number | null = null;
  private reconnectAttempt = 0;
  private shouldReconnect = true;
  private reconnectTimer: any = null;

  public readonly metrics: TransportMetrics = {
    txFrames: 0,
    rxFrames: 0,
    txBytes: 0,
    rxBytes: 0,
    connectedAt: 0,
  };

  constructor(
    public readonly url: string,
    private readonly onFrame: FrameHandler,
    private readonly onStateChange: StateChangeHandler
  ) {}

  public connect(): void {
    this.shouldReconnect = true;
    this.cancelReconnect();
    this.initSocket();
  }

  private initSocket(): void {
    if (!this.shouldReconnect || this.startingGeneration === this.generation ||
        (this.ws && (this.ws.readyState === WebSocket.OPEN || this.ws.readyState === WebSocket.CONNECTING))) {
      return;
    }

    const generation = ++this.generation;
    this.startingGeneration = generation;
    this.ws = null;
    this.onStateChange('CONNECTING');
    // State listeners can synchronously close or replace this connection.
    if (generation !== this.generation || !this.shouldReconnect) return;
    try {
      const socket = new WebSocket(this.url);
      const decoder = new FrameDecoder();
      this.ws = socket;
      socket.binaryType = 'arraybuffer';
      const active = () => generation === this.generation && this.ws === socket;

      socket.onopen = () => {
        if (!active()) return;
        this.reconnectAttempt = 0;
        this.metrics.connectedAt = Date.now();
        this.onStateChange('OPEN');
      };

      socket.onmessage = (event: MessageEvent) => {
        if (!active() || socket.readyState !== WebSocket.OPEN) return;
        if (event.data instanceof ArrayBuffer) {
          const bytes = new Uint8Array(event.data);
          this.metrics.rxBytes += bytes.length;
          decoder.append(bytes);

          let frame: Frame | null;
          // An onFrame listener may synchronously replace the connection.
          while (active() && (frame = decoder.nextFrame()) !== null) {
            this.metrics.rxFrames++;
            this.onFrame(frame);
          }
        }
      };

      socket.onclose = () => {
        if (!active()) return;
        this.ws = null;
        this.onStateChange('CLOSED');
        if (generation === this.generation && this.shouldReconnect) {
          this.scheduleReconnect(generation);
        }
      };

      socket.onerror = (err) => {
        if (active()) console.warn('Vibe WebSocket error:', err);
      };
    } catch (e) {
      if (generation === this.generation) {
        console.error('Failed to create WebSocket:', e);
        if (this.shouldReconnect) this.scheduleReconnect(generation);
      }
    } finally {
      if (this.startingGeneration === generation) this.startingGeneration = null;
    }
  }

  public send(frame: Frame): boolean {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
      return false;
    }

    try {
      const bytes = FrameEncoder.encode(frame);
      this.ws.send(bytes.buffer);
      this.metrics.txFrames++;
      this.metrics.txBytes += bytes.length;
      return true;
    } catch (e) {
      console.error('Error sending frame:', e);
      return false;
    }
  }

  private cancelReconnect(): void {
    if (this.reconnectTimer !== null) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
  }

  private scheduleReconnect(generation: number): void {
    if (this.reconnectTimer !== null) return;
    this.reconnectAttempt++;
    const delay = Math.min(500 * Math.pow(1.5, this.reconnectAttempt - 1), 15000);
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      if (generation === this.generation && this.shouldReconnect) this.initSocket();
    }, delay);
  }

  public close(): void {
    this.shouldReconnect = false;
    ++this.generation;
    this.startingGeneration = null;
    this.cancelReconnect();
    const socket = this.ws;
    this.ws = null;
    if (socket) socket.close();
    this.onStateChange('CLOSED');
  }

  public isOpen(): boolean {
    return this.ws !== null && this.ws.readyState === WebSocket.OPEN;
  }
}
