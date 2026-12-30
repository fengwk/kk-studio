import { create, toBinary } from '@bufbuild/protobuf'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { RelayOpenSchema } from '@/shared/api/generated/control_pb'
import { ErrorCode } from './frame'
import { daemonNoiseOptions, relaySession } from './relay'
import { MuxError, type MuxSession, type MuxStream } from './session'
import { offerWebRTC } from './webrtc'

export interface DaemonTarget {
  environmentId: string
  daemonInstanceId: string
  daemonPublicKey: string
  p2p: { stunUrls: string[] } | null
}
export type ConnectionRoute = 'Idle' | 'Connecting' | 'Relay' | 'P2P'
type StreamRoute = 'Relay' | 'P2P'
export class RegrantRequiredError extends Error {}
export class TargetChangedError extends RegrantRequiredError {}

export interface DaemonEvents {
  openRelayStream(params: Uint8Array, signal?: AbortSignal): Promise<MuxStream>
  exchangeP2pOffer(target: DaemonTarget, offer: string, signal?: AbortSignal): Promise<string>
}

type Carrier = Pick<MuxSession, 'draining' | 'closed' | 'goAway' | 'openStream' | 'close'>
type Connect = (target: DaemonTarget, events: DaemonEvents, signal: AbortSignal) => Promise<Carrier>

const connectRelay: Connect = async (target, events, signal) => {
  const timeout = AbortSignal.any([signal, AbortSignal.timeout(15_000)])
  if (!isCanonicalPositiveSigned64(target.environmentId)) throw new Error('Invalid environment ID')
  const params = toBinary(RelayOpenSchema, create(RelayOpenSchema, {
    environmentId: BigInt(target.environmentId), daemonInstanceId: target.daemonInstanceId,
  }))
  const options = daemonNoiseOptions(target.daemonPublicKey)
  let relay: MuxStream
  try {
    relay = await events.openRelayStream(params, timeout)
  } catch (error) {
    if (error instanceof MuxError && error.code === ErrorCode.REFUSED_STREAM && error.message === 'TARGET_CHANGED') {
      throw new TargetChangedError('Daemon instance changed', { cause: error })
    }
    if (error instanceof MuxError && error.code === ErrorCode.UNAUTHORIZED) {
      throw new RegrantRequiredError('Daemon connection grant is unavailable', { cause: error })
    }
    throw error
  }
  const session = relaySession(relay, options)
  const abort = () => session.close()
  timeout.addEventListener('abort', abort, { once: true })
  try {
    timeout.throwIfAborted()
    await session.ready
    return session
  } catch (error) {
    session.close()
    if (signal.aborted) throw signal.reason
    throw new RegrantRequiredError('Daemon handshake failed', { cause: error })
  } finally {
    timeout.removeEventListener('abort', abort)
  }
}

const connectP2p: Connect = async (target, events, signal) => {
  const timeout = AbortSignal.any([signal, AbortSignal.timeout(10_000)])
  const carrier = await offerWebRTC(target.p2p!.stunUrls,
    (offer, offerSignal) => events.exchangeP2pOffer(target, offer, offerSignal), timeout)
  const options = daemonNoiseOptions(target.daemonPublicKey)
  const session = carrier.connect(options)
  const abort = () => session.close()
  timeout.addEventListener('abort', abort, { once: true })
  try {
    timeout.throwIfAborted()
    await session.ready
    return session
  } catch (error) {
    session.close()
    throw error
  } finally {
    timeout.removeEventListener('abort', abort)
  }
}

interface Entry {
  target: DaemonTarget
  events: DaemonEvents
  controller: AbortController
  current?: { session: Carrier; route: StreamRoute }
  connecting?: Promise<void>
  upgrading?: Promise<void>
  retry?: ReturnType<typeof setTimeout>
  idle?: ReturnType<typeof setTimeout>
  active: number
  p2pDelay: number
  reconnectDelay: number
  retryAt: number
}

function untilAborted<T>(promise: Promise<T>, signal?: AbortSignal): Promise<T> {
  if (!signal) return promise
  return new Promise((resolve, reject) => {
    const abort = () => reject(signal.reason)
    signal.addEventListener('abort', abort, { once: true })
    if (signal.aborted) abort()
    void promise.then(resolve, reject).finally(() => signal.removeEventListener('abort', abort))
  })
}

export class DaemonConnections {
  // Draining sessions can outlive both their route and their entry.
  private readonly sessions = new Set<Carrier>()
  private readonly entries = new Map<string, Entry>()
  private readonly environments = new Map<string, string>()
  private readonly listeners = new Set<() => void>()

  constructor(private readonly relay = connectRelay, private readonly direct = connectP2p,
    private readonly canUpgrade = () => typeof RTCPeerConnection !== 'undefined', private readonly random = Math.random) {}

  subscribe = (listener: () => void) => {
    this.listeners.add(listener)
    return () => { this.listeners.delete(listener) }
  }

  getRoute = (environmentId: string): ConnectionRoute => {
    const instance = this.environments.get(environmentId)
    const entry = instance && this.entries.get(instance)
    return entry ? entry.current?.route ?? (entry.active > 0 ? 'Connecting' : 'Idle') : 'Idle'
  }

  closeAll = () => {
    if (this.entries.size === 0 && this.environments.size === 0 && this.sessions.size === 0) return
    const sessions = [...this.sessions]
    this.sessions.clear()
    const entries = [...this.entries.values()]
    this.entries.clear()
    this.environments.clear()
    for (const entry of entries) {
      clearTimeout(entry.idle)
      entry.idle = undefined
      clearTimeout(entry.retry)
      entry.retry = undefined
      entry.controller.abort(new Error('Daemon connections closed'))
      entry.current = undefined
    }
    for (const session of sessions) session.close()
    this.emit()
  }

  async openStream(target: DaemonTarget, type: string, params: Uint8Array, priority: number,
    signal: AbortSignal | undefined, events: DaemonEvents): Promise<{ stream: MuxStream; route: StreamRoute }> {
    signal?.throwIfAborted()
    const id = target.daemonInstanceId
    let entry = this.entries.get(id)
    if (!entry) {
      entry = { target, events, controller: new AbortController(), active: 0, p2pDelay: 30_000,
        reconnectDelay: 250, retryAt: 0 }
      this.entries.set(id, entry)
    }
    this.environments.set(target.environmentId, id)
    const wasP2pAllowed = entry.target.p2p !== null
    entry.target = target
    entry.events = events
    if (target.p2p === null) {
      clearTimeout(entry.retry)
      entry.retry = undefined
      if (entry.current?.route === 'P2P') {
        const previous = entry.current
        entry.current = undefined
        previous.session.goAway(ErrorCode.NO_ERROR, '', Infinity)
      }
    }
    const currentEntry = entry
    clearTimeout(entry.idle)
    entry.active++
    this.emit()
    try {
      while (!entry.current) {
        entry.controller.signal.throwIfAborted()
        // The Daemon retires the relay once it has the direct session, possibly before this side does.
        entry.connecting ??= (entry.upgrading ?? this.connect(entry)).finally(() => { currentEntry.connecting = undefined })
        try {
          await untilAborted(entry.connecting, signal)
        } catch (error) {
          if (error instanceof RegrantRequiredError || error instanceof TypeError || signal?.aborted ||
              entry.controller.signal.aborted) throw error
          // Carrier failures back off while an opener is still waiting for a session.
        }
      }
      entry.controller.signal.throwIfAborted()
      this.scheduleUpgrade(entry, wasP2pAllowed ? entry.p2pDelay : 0)
      signal?.throwIfAborted()
      const { session, route } = entry.current
      const stream = session.openStream(type, params, priority)
      const abort = () => stream.reset()
      signal?.addEventListener('abort', abort, { once: true })
      void stream.closed.then(() => {
        signal?.removeEventListener('abort', abort)
        this.release(currentEntry)
      })
      void stream.accepted.then(() => { currentEntry.reconnectDelay = 250 }, () => {})
      return { stream, route }
    } catch (error) {
      this.release(entry)
      throw error
    }
  }

  private emit() {
    for (const listener of this.listeners) listener()
  }

  private release(entry: Entry) {
    if (--entry.active !== 0 || entry.controller.signal.aborted) return
    clearTimeout(entry.retry)
    entry.retry = undefined
    entry.idle = setTimeout(() => this.retire(entry), 60_000)
    if (!entry.current) this.emit()
  }

  private retire(entry: Entry) {
    const id = entry.target.daemonInstanceId
    if (this.entries.get(id) !== entry) return
    this.entries.delete(id)
    for (const [environmentId, instance] of this.environments) {
      if (instance === id) this.environments.delete(environmentId)
    }
    clearTimeout(entry.idle)
    clearTimeout(entry.retry)
    entry.controller.abort()
    entry.current?.session.goAway()
    this.emit()
  }

  private backoff(entry: Entry) {
    entry.retryAt = Date.now() + entry.reconnectDelay * (0.8 + this.random() * 0.4)
    entry.reconnectDelay = Math.min(entry.reconnectDelay * 2, 10_000)
  }

  private async connect(entry: Entry) {
    const signal = entry.controller.signal
    signal.throwIfAborted()
    const delay = entry.retryAt - Date.now()
    if (delay > 0) await untilAborted(new Promise(resolve => setTimeout(resolve, delay)), signal)
    signal.throwIfAborted()
    try {
      const relayPromise = this.relay(entry.target, entry.events, signal)
      void relayPromise.then(session => {
        if (signal.aborted) session.close()
      }, () => {})
      const session = await untilAborted(relayPromise, signal)
      if (signal.aborted) {
        session.close()
        throw signal.reason
      }
      this.select(entry, session, 'Relay')
      this.scheduleUpgrade(entry, 0)
    } catch (error) {
      if (signal.aborted) throw error
      if (error instanceof RegrantRequiredError) this.retire(entry)
      else this.backoff(entry)
      throw error
    }
  }

  private select(entry: Entry, session: Carrier, route: StreamRoute) {
    if (entry.controller.signal.aborted) {
      session.close()
      return
    }
    this.sessions.add(session)
    void session.closed.then(() => this.sessions.delete(session))
    const previous = entry.current
    entry.current = { session, route }
    if (previous) previous.session.goAway(ErrorCode.NO_ERROR, '', Infinity)
    void session.draining.then(() => {
      if (entry.controller.signal.aborted || entry.current?.session !== session) return
      entry.current = undefined
      this.backoff(entry)
      this.emit()
    })
    this.emit()
  }

  private scheduleUpgrade(entry: Entry, delay: number) {
    if (entry.controller.signal.aborted || !entry.active || !entry.target.p2p || !this.canUpgrade() || entry.upgrading || entry.retry ||
        entry.current?.route !== 'Relay') return
    entry.retry = setTimeout(() => {
      entry.retry = undefined
      if (entry.controller.signal.aborted || entry.current?.route !== 'Relay') return
      entry.upgrading = this.upgrade(entry).finally(() => {
        entry.upgrading = undefined
        if (entry.controller.signal.aborted) return
        if (entry.current?.route === 'P2P') {
          entry.p2pDelay = 30_000
          return
        }
        const delay = entry.p2pDelay
        entry.p2pDelay = Math.min(delay * 2, 300_000)
        this.scheduleUpgrade(entry, delay)
      })
    }, delay)
  }

  private async upgrade(entry: Entry) {
    const signal = entry.controller.signal
    try {
      const directPromise = this.direct(entry.target, entry.events, signal)
      void directPromise.then(session => {
        if (signal.aborted) session.close()
      }, () => {})
      const session = await untilAborted(directPromise, signal)
      if (signal.aborted || !entry.active || !entry.target.p2p) session.close()
      else this.select(entry, session, 'P2P')
    } catch {
      // Relay remains available when direct connectivity is unavailable.
    }
  }
}

export const daemonConnections = new DaemonConnections()
