import type { MuxStream } from '@/platform/mux'
import type {
  ApplicationEventClientMessage,
  ApplicationEventServerMessage,
} from '@/platform/app-events/protocol'
import { notifySessionExpired } from '@/shared/api/session-expiry'
import { createApplicationEventMuxChannel } from '@/platform/app-events/channel'
import type { ApplicationEventChannel, ApplicationEventChannelFactory } from '@/platform/app-events/channel'

/**
 * 连接状态：connecting 包括建连与等待 connected；ready 才代表服务端确认身份。
 * backoff 表示可恢复断线，stopped 表示手动断开或协议/策略错误。
 */
type ApplicationEventConnectionStatus = 'idle' | 'connecting' | 'ready' | 'backoff' | 'stopped'
type ApplicationEventConnectionBackoffCause =
  | 'transport-lost'
  | 'handshake-timeout'
  | 'liveness-timeout'
  | 'server-restart'
type ApplicationEventConnectionStopCause = 'manual' | 'protocol' | 'policy'
type ApplicationEventConnectionReason =
  | { kind: 'connecting'; transportOpen: boolean }
  | { kind: 'version-changed'; reason: string }
  | { kind: 'backoff'; cause: ApplicationEventConnectionBackoffCause; retryAt: number }
  | { kind: 'stopped'; cause: ApplicationEventConnectionStopCause }

export interface ApplicationEventConnectionState {
  status: ApplicationEventConnectionStatus
  reason: ApplicationEventConnectionReason | null
}

interface ApplicationEventConnectionOptions {
  url: string
  /** Unit tests inject a typed application channel; production uses Mux over WebSocket. */
  channelFactory?: ApplicationEventChannelFactory
  onOpen?: () => void
  onMessage?: (message: ApplicationEventServerMessage) => void
  onClose?: () => void
}

const RECONNECT_BACKOFF_MS = [250, 500, 1000, 2000, 5000, 10000]
const RECONNECT_JITTER_RATIO = 0.2
const CLOSE_CODE_RESTART = 1012
const CLOSE_CODE_STUDIO_VERSION_CHANGED = 4000
const CLOSE_CODE_STOP_CAUSE: ReadonlyMap<number, 'protocol' | 'policy'> = new Map([
  [1002, 'protocol'],
  [1008, 'policy'],
])
const HANDSHAKE_BUDGET_MS = 15_000
const LIVENESS_MISSED_HEARTBEATS = 3

/** Application-lifetime connection and recovery policy above the typed event channel. */
export class ApplicationEventConnection {
  private readonly url: string
  private readonly channelFactory: ApplicationEventChannelFactory
  private readonly onOpen?: () => void
  private readonly onMessage?: (message: ApplicationEventServerMessage) => void
  private readonly onClose?: () => void
  private channel: ApplicationEventChannel | null = null
  private channelOpen = false
  private generation = 0
  private state: ApplicationEventConnectionState = { status: 'idle', reason: null }
  private readonly stateListeners = new Set<(state: ApplicationEventConnectionState) => void>()
  private reconnectTimer: number | null = null
  private handshakeTimer: number | null = null
  private livenessTimer: number | null = null
  private backoffIndex = 0
  private stopped = true
  private terminal = false
  private listenersAttached = false
  private closeNotified = false
  private heartbeatIntervalMillis = 0
  private lastReceivedAt = 0

  constructor(options: ApplicationEventConnectionOptions) {
    this.url = options.url
    this.channelFactory = options.channelFactory ?? ((url, handlers) =>
      createApplicationEventMuxChannel(url, handlers))
    this.onOpen = options.onOpen
    this.onMessage = options.onMessage
    this.onClose = options.onClose
  }

  getStatus(): ApplicationEventConnectionStatus {
    return this.state.status
  }

  getState(): ApplicationEventConnectionState {
    return this.state
  }

  subscribeState(listener: (state: ApplicationEventConnectionState) => void): () => void {
    this.stateListeners.add(listener)
    listener(this.state)
    return () => this.stateListeners.delete(listener)
  }

  connect(): void {
    if (this.terminal || this.channel != null || this.reconnectTimer != null) return
    this.attachLifecycleListeners()
    this.stopped = false
    const generation = ++this.generation
    this.closeNotified = false
    this.channelOpen = false
    this.setState('connecting', { kind: 'connecting', transportOpen: false })
    this.armHandshakeTimer()
    try {
      this.channel = this.channelFactory(this.url, {
        onOpen: () => {
          if (!this.isCurrent(generation)) return
          this.channelOpen = true
          this.setState('connecting', { kind: 'connecting', transportOpen: true })
          this.onOpen?.()
        },
        onMessage: (message) => {
          if (this.isCurrent(generation)) this.handleServerMessage(message)
        },
        onProtocolError: () => {
          if (this.isCurrent(generation)) this.stopTerminal('protocol')
        },
        onClose: ({ code, reason }) => this.handleChannelClose(generation, code, reason),
      })
    } catch {
      this.clearWatchdogs()
      this.scheduleReconnect('transport-lost')
    }
  }

  disconnect(): void {
    if (this.state.reason?.kind === 'version-changed') return
    this.stopped = true
    this.generation += 1
    this.detachLifecycleListeners()
    this.clearWatchdogs()
    if (this.reconnectTimer != null) {
      window.clearTimeout(this.reconnectTimer)
      this.reconnectTimer = null
    }
    this.safeClose(this.channel)
    this.channel = null
    this.channelOpen = false
    this.notifyClosed()
    this.setState('stopped', { kind: 'stopped', cause: 'manual' })
  }

  send(message: ApplicationEventClientMessage): boolean {
    if (!this.channelOpen || this.channel == null) return false
    try {
      return this.channel.send(message)
    } catch {
      const channel = this.channel
      if (!this.safeClose(channel)) this.abandonChannel(channel)
      return false
    }
  }

  openRelayStream(params: Uint8Array, signal?: AbortSignal): Promise<MuxStream> {
    const channel = this.channel
    if (!this.channelOpen || channel == null || channel.openRelayStream == null) {
      return Promise.reject(new Error('application event connection cannot open a relay stream'))
    }
    try {
      return channel.openRelayStream(params, signal)
    } catch (error) {
      return Promise.reject(error)
    }
  }

  private handleChannelClose(generation: number, code: number, reason: string): void {
    if (!this.isCurrent(generation)) return
    this.clearWatchdogs()
    this.channel = null
    this.channelOpen = false
    this.notifyClosed()
    if (code === 4001) {
      this.disconnect()
      notifySessionExpired()
      return
    }
    if (code === CLOSE_CODE_STUDIO_VERSION_CHANGED && reason === 'STUDIO_VERSION_CHANGED') {
      this.stopTerminal('version-changed', reason)
      return
    }
    const stopCause = CLOSE_CODE_STOP_CAUSE.get(code)
    if (stopCause != null) {
      this.stopTerminal(stopCause)
      return
    }
    if (code === CLOSE_CODE_RESTART) {
      this.scheduleReconnect('server-restart', 0)
      return
    }
    this.scheduleReconnect('transport-lost')
  }

  private handleServerMessage(message: ApplicationEventServerMessage): void {
    if (message.type === 'connected' && this.state.status === 'connecting') {
      this.completeHandshake(Number(message.heartbeatIntervalMillis))
    } else if (this.state.status === 'ready') {
      this.lastReceivedAt = Date.now()
      this.armLivenessTimer()
    }
    this.onMessage?.(message)
    if (message.type === 'error' && message.code === 'INVALID_FRAME' && message.resource == null) {
      this.stopTerminal('protocol')
    }
  }

  private completeHandshake(heartbeatIntervalMillis: number): void {
    this.clearHandshakeTimer()
    this.backoffIndex = 0
    this.heartbeatIntervalMillis = heartbeatIntervalMillis
    this.lastReceivedAt = Date.now()
    this.setState('ready', null)
    this.armLivenessTimer()
  }

  private armHandshakeTimer(): void {
    this.clearHandshakeTimer()
    this.handshakeTimer = window.setTimeout(() => {
      this.handshakeTimer = null
      if (this.stopped || this.state.status !== 'connecting') return
      this.fenceAndBackoff('handshake-timeout')
    }, HANDSHAKE_BUDGET_MS)
  }

  private clearHandshakeTimer(): void {
    if (this.handshakeTimer != null) {
      window.clearTimeout(this.handshakeTimer)
      this.handshakeTimer = null
    }
  }

  private armLivenessTimer(): void {
    this.clearLivenessTimer()
    const budget = LIVENESS_MISSED_HEARTBEATS * this.heartbeatIntervalMillis
    const delay = Math.max(this.lastReceivedAt + budget - Date.now(), 0)
    this.livenessTimer = window.setTimeout(() => {
      this.livenessTimer = null
      this.checkLiveness()
    }, delay)
  }

  private clearLivenessTimer(): void {
    if (this.livenessTimer != null) {
      window.clearTimeout(this.livenessTimer)
      this.livenessTimer = null
    }
  }

  private checkLiveness(): void {
    if (this.stopped || this.state.status !== 'ready' || this.channel == null) return
    const budget = LIVENESS_MISSED_HEARTBEATS * this.heartbeatIntervalMillis
    if (Date.now() - this.lastReceivedAt < budget) {
      this.armLivenessTimer()
      return
    }
    this.fenceAndBackoff('liveness-timeout')
  }

  private fenceAndBackoff(cause: ApplicationEventConnectionBackoffCause): void {
    this.generation += 1
    this.clearWatchdogs()
    const channel = this.channel
    this.channel = null
    this.channelOpen = false
    this.notifyClosed()
    this.safeClose(channel)
    this.scheduleReconnect(cause)
  }

  private scheduleReconnect(cause: ApplicationEventConnectionBackoffCause, delayMs?: number): void {
    if (this.stopped || this.reconnectTimer != null) return
    let delay = delayMs
    if (delay == null) {
      const base = RECONNECT_BACKOFF_MS[this.backoffIndex] ?? RECONNECT_BACKOFF_MS.at(-1) ?? 10000
      this.backoffIndex = Math.min(this.backoffIndex + 1, RECONNECT_BACKOFF_MS.length - 1)
      delay = base + Math.floor(Math.random() * base * RECONNECT_JITTER_RATIO)
    }
    this.setState('backoff', { kind: 'backoff', cause, retryAt: Date.now() + delay })
    this.reconnectTimer = window.setTimeout(() => {
      this.reconnectTimer = null
      this.connect()
    }, delay)
  }

  private retryNow(): void {
    if (this.stopped) return
    if (this.state.status === 'ready') {
      this.checkLiveness()
      return
    }
    if (this.channel != null) return
    if (this.reconnectTimer != null) {
      window.clearTimeout(this.reconnectTimer)
      this.reconnectTimer = null
    }
    this.backoffIndex = 0
    this.connect()
  }

  private abandonChannel(channel: ApplicationEventChannel | null): void {
    if (channel == null || this.channel !== channel) return
    this.generation += 1
    this.clearWatchdogs()
    this.channel = null
    this.channelOpen = false
    this.notifyClosed()
    this.scheduleReconnect('transport-lost')
  }

  private safeClose(channel: ApplicationEventChannel | null): boolean {
    if (channel == null) return true
    try {
      channel.close()
      return true
    } catch {
      return false
    }
  }

  private stopTerminal(cause: 'protocol' | 'policy' | 'version-changed', closeReason = ''): void {
    this.terminal = true
    this.stopped = true
    this.generation += 1
    this.detachLifecycleListeners()
    this.clearWatchdogs()
    if (this.reconnectTimer != null) {
      window.clearTimeout(this.reconnectTimer)
      this.reconnectTimer = null
    }
    this.safeClose(this.channel)
    this.channel = null
    this.channelOpen = false
    this.notifyClosed()
    this.setState(
      'stopped',
      cause === 'version-changed' ? { kind: 'version-changed', reason: closeReason } : { kind: 'stopped', cause },
    )
  }

  private clearWatchdogs(): void {
    this.clearHandshakeTimer()
    this.clearLivenessTimer()
  }

  private notifyClosed(): void {
    if (this.closeNotified) return
    this.closeNotified = true
    this.onClose?.()
  }

  private isCurrent(generation: number): boolean {
    return !this.stopped && generation === this.generation
  }

  private setState(status: ApplicationEventConnectionStatus, reason: ApplicationEventConnectionReason | null): void {
    this.state = { status, reason }
    for (const listener of [...this.stateListeners]) {
      try {
        listener(this.state)
      } catch (error) {
        console.error('application event state listener failed', error)
      }
    }
  }

  private attachLifecycleListeners(): void {
    if (this.listenersAttached) return
    this.listenersAttached = true
    window.addEventListener('online', this.handleOnline)
    document.addEventListener('visibilitychange', this.handleVisibilityChange)
  }

  private detachLifecycleListeners(): void {
    if (!this.listenersAttached) return
    this.listenersAttached = false
    window.removeEventListener('online', this.handleOnline)
    document.removeEventListener('visibilitychange', this.handleVisibilityChange)
  }

  private readonly handleOnline = (): void => this.retryNow()

  private readonly handleVisibilityChange = (): void => {
    if (document.visibilityState === 'visible') this.retryNow()
  }
}

/** Create ws(s)://<host>/ws/client with the running Studio build version. */
export function createApplicationEventUrl(buildVersion = __STUDIO_VERSION__): string {
  const url = new URL('/ws/client', window.location.href)
  url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:'
  url.search = new URLSearchParams({ build: buildVersion }).toString()
  url.hash = ''
  return url.toString()
}
