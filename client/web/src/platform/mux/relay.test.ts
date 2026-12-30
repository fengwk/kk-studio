import { fromBinary } from '@bufbuild/protobuf'
import { x25519 } from '@noble/curves/ed25519.js'
import { afterEach, expect, it, vi } from 'vitest'
import { RelayOpenSchema } from '@/shared/api/generated/control_pb'
import { DaemonConnections, TargetChangedError, type DaemonEvents, type DaemonTarget } from './daemon-connections'
import { ErrorCode } from './frame'
import { relayPublicKey } from './relay'
import { MuxError, MuxSession, type MuxIncomingStream, type MuxSessionOptions } from './session'

const key = Uint8Array.from({ length: 32 }, (_, index) => 200 - index)
const target = {
  environmentId: '9007199254740993', daemonInstanceId: 'instance',
  daemonPublicKey: btoa(String.fromCharCode(...x25519.getPublicKey(key))).replaceAll('+', '-').replaceAll('/', '_').replace(/=$/, ''),
  p2p: { stunUrls: [] },
}
const params = new Uint8Array()
const events = { openRelayStream: vi.fn(), exchangeP2pOffer: vi.fn() }

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: Error) => void
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

function carrier() {
  const draining = deferred<void>()
  const closed = deferred<MuxError>()
  const streams: Array<() => void> = []
  function finish() {
    draining.resolve()
    for (const end of streams) end()
    closed.resolve(new MuxError(ErrorCode.STREAM_CLOSED, 'Transport closed'))
  }
  return {
    draining: draining.promise,
    /** The Daemon announces GOAWAY; earlier streams keep running. */
    retire: draining.resolve,
    goAway: vi.fn(() => draining.resolve()),
    closed: closed.promise,
    finish,
    close: vi.fn(finish),
    openStream: vi.fn(() => {
      const { promise, resolve } = deferred<void>()
      streams.push(resolve)
      return {
        id: 1, type: 'file', priority: 2, accepted: Promise.resolve(params), closed: promise,
        async write() {}, async closeWrite() {}, reset() { resolve() },
        [Symbol.asyncIterator]() { return { next: async () => ({ done: true as const, value: undefined }) } },
      }
    }),
    streams,
  }
}

afterEach(() => {
  vi.useRealTimers()
  vi.resetAllMocks()
})

it('shares concurrent first use and releases 60 seconds after the last stream ends', async () => {
  vi.useFakeTimers()
  const relay = carrier()
  const connect = vi.fn(async () => relay)
  const connections = new DaemonConnections(connect, undefined, () => false)
  const first = connections.openStream(target, 'file', params, 2, undefined, events)
  const second = connections.openStream(target, 'file', params, 2, undefined, events)
  expect(connections.getRoute(target.environmentId)).toBe('Connecting')
  expect((await Promise.all([first, second])).map(result => result.route)).toEqual(['Relay', 'Relay'])
  expect(connect).toHaveBeenCalledOnce()
  relay.streams[0]()
  await vi.advanceTimersByTimeAsync(60_000)
  expect(relay.goAway).not.toHaveBeenCalled()
  relay.streams[1]()
  await vi.advanceTimersByTimeAsync(59_999)
  expect(connections.getRoute(target.environmentId)).toBe('Relay')
  await vi.advanceTimersByTimeAsync(1)
  expect(relay.goAway).toHaveBeenCalledOnce()
  expect(connections.getRoute(target.environmentId)).toBe('Idle')
})

it('retries direct connectivity after 30 seconds and drains the relay when switching', async () => {
  vi.useFakeTimers()
  const relay = carrier()
  const direct = carrier()
  const upgrade = vi.fn().mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(direct)
  const connections = new DaemonConnections(async () => relay, upgrade, () => true)
  expect((await connections.openStream(target, 'file', params, 2, undefined, events)).route).toBe('Relay')
  await vi.advanceTimersByTimeAsync(29_999)
  expect(upgrade).toHaveBeenCalledOnce()
  expect(relay.goAway).not.toHaveBeenCalled()
  await vi.advanceTimersByTimeAsync(1)
  expect(upgrade).toHaveBeenCalledTimes(2)
  expect(relay.goAway).toHaveBeenCalledWith(ErrorCode.NO_ERROR, '', Infinity)
  expect(relay.close).not.toHaveBeenCalled()
  expect((await connections.openStream(target, 'file', params, 2, undefined, events)).route).toBe('P2P')
})

it('uses relay for new streams when a fresh grant no longer permits P2P', async () => {
  vi.useFakeTimers()
  const firstRelay = carrier()
  const secondRelay = carrier()
  const direct = carrier()
  const connect = vi.fn().mockResolvedValueOnce(firstRelay).mockResolvedValueOnce(secondRelay)
  const upgrade = vi.fn(async () => direct)
  const connections = new DaemonConnections(connect, upgrade, () => true)
  await connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(0)
  expect(connections.getRoute(target.environmentId)).toBe('P2P')
  const opened = await connections.openStream({ ...target, p2p: null }, 'file', params, 2, undefined, events)
  expect(opened.route).toBe('Relay')
  expect(direct.goAway).toHaveBeenCalledOnce()
  expect(direct.openStream).not.toHaveBeenCalled()
  await vi.advanceTimersByTimeAsync(300_000)
  expect(upgrade).toHaveBeenCalledOnce()
})

it('closeAll ends draining P2P streams once after reverting to relay', async () => {
  vi.useFakeTimers()
  const first = carrier()
  const direct = carrier()
  const replacement = carrier()
  const connect = vi.fn().mockResolvedValueOnce(first).mockResolvedValueOnce(replacement)
  const connections = new DaemonConnections(connect, async () => direct, () => true)
  await connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(0)
  const lease = await connections.openStream(target, 'file', params, 2, undefined, events)
  expect(lease.route).toBe('P2P')
  const ended = vi.fn()
  const result = direct.openStream.mock.results[0]
  if (result.type !== 'return') throw new Error('Expected a direct stream')
  void result.value.closed.then(ended)
  first.finish()
  const next = await connections.openStream({ ...target, p2p: null }, 'file', params, 2, undefined, events)
  expect(next.route).toBe('Relay')
  expect(direct.goAway).toHaveBeenCalledWith(ErrorCode.NO_ERROR, '', Infinity)
  next.stream.reset()
  await vi.advanceTimersByTimeAsync(60_000)
  expect(connections.getRoute(target.environmentId)).toBe('Relay')
  expect(ended).not.toHaveBeenCalled()

  connections.closeAll()
  connections.closeAll()
  await vi.advanceTimersByTimeAsync(0)
  expect(ended).toHaveBeenCalledOnce()
  expect(direct.close).toHaveBeenCalledOnce()
  expect(replacement.close).toHaveBeenCalledOnce()
  expect(first.close).not.toHaveBeenCalled()
})

it.each(['the last stream ended', 'a fresh grant forbids P2P'])('closes a direct session that arrives after %s', async reason => {
  vi.useFakeTimers()
  const relay = carrier()
  const late = carrier()
  const direct = deferred<ReturnType<typeof carrier>>()
  const connections = new DaemonConnections(async () => relay, () => direct.promise, () => true)
  await connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(0)
  if (reason === 'the last stream ended') relay.streams[0]()
  else await connections.openStream({ ...target, p2p: null }, 'file', params, 2, undefined, events)
  direct.resolve(late)
  await vi.advanceTimersByTimeAsync(0)
  expect(late.close).toHaveBeenCalledOnce()
  expect(relay.goAway).not.toHaveBeenCalled()
  expect(connections.getRoute(target.environmentId)).toBe('Relay')
})

it('runs one direct upgrade at a time', async () => {
  vi.useFakeTimers()
  const upgrade = vi.fn(() => new Promise<never>(() => {}))
  const connections = new DaemonConnections(async () => carrier(), upgrade, () => true)
  await connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(0)
  await connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(300_000)
  expect(upgrade).toHaveBeenCalledOnce()
})

it('retries after 30 seconds again once a direct session worked', async () => {
  vi.useFakeTimers()
  const direct = carrier()
  const upgrade = vi.fn().mockResolvedValueOnce(direct).mockRejectedValue(new Error('offline'))
  const connections = new DaemonConnections(async () => carrier(), upgrade, () => true, () => 0.5)
  await connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(0)
  expect(connections.getRoute(target.environmentId)).toBe('P2P')
  direct.retire()
  await vi.advanceTimersByTimeAsync(0)
  const opened = connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(250)
  expect((await opened).route).toBe('Relay')
  await vi.advanceTimersByTimeAsync(1)
  expect(upgrade).toHaveBeenCalledTimes(2)
  await vi.advanceTimersByTimeAsync(29_999)
  expect(upgrade).toHaveBeenCalledTimes(2)
  await vi.advanceTimersByTimeAsync(1)
  expect(upgrade).toHaveBeenCalledTimes(3)
})

it('reconnects after a carrier failure with doubled backoff while an opener waits', async () => {
  vi.useFakeTimers()
  const relay = carrier()
  const connect = vi.fn().mockRejectedValueOnce(new Error('disconnected')).mockRejectedValueOnce(new Error('disconnected'))
    .mockResolvedValueOnce(relay)
  const connections = new DaemonConnections(connect, undefined, () => false, () => 0.5)
  const opened = connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(249)
  expect(connect).toHaveBeenCalledOnce()
  await vi.advanceTimersByTimeAsync(1)
  expect(connect).toHaveBeenCalledTimes(2)
  await vi.advanceTimersByTimeAsync(499)
  expect(connect).toHaveBeenCalledTimes(2)
  await vi.advanceTimersByTimeAsync(1)
  expect((await opened).route).toBe('Relay')
  expect(connect).toHaveBeenCalledTimes(3)
})

it('replaces a session the Daemon retired while its streams still run', async () => {
  vi.useFakeTimers()
  const retired = carrier()
  const replacement = carrier()
  const connect = vi.fn().mockResolvedValueOnce(retired).mockResolvedValueOnce(replacement)
  const connections = new DaemonConnections(connect, undefined, () => false, () => 0.5)
  await connections.openStream(target, 'file', params, 2, undefined, events)
  retired.retire()
  await vi.advanceTimersByTimeAsync(0)
  expect(connections.getRoute(target.environmentId)).toBe('Connecting')
  const opened = connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(250)
  expect((await opened).route).toBe('Relay')
  expect(replacement.openStream).toHaveBeenCalledOnce()
  expect(retired.openStream).toHaveBeenCalledOnce()
  expect(retired.close).not.toHaveBeenCalled()
})

it.each([
  { outcome: 'completes', route: 'P2P', relays: 1 },
  { outcome: 'fails', route: 'Relay', relays: 2 },
])('waits for a pending upgrade when the Daemon retires the relay first, and it $outcome', async ({ outcome, route, relays }) => {
  vi.useFakeTimers()
  const relay = carrier()
  const connect = vi.fn().mockResolvedValueOnce(relay).mockResolvedValueOnce(carrier())
  const direct = deferred<ReturnType<typeof carrier>>()
  const connections = new DaemonConnections(connect, () => direct.promise, () => true)
  await connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(0)
  relay.retire()
  await vi.advanceTimersByTimeAsync(0)
  const opened = connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(5_000)
  expect(connect).toHaveBeenCalledOnce()
  if (outcome === 'completes') direct.resolve(carrier())
  else direct.reject(new Error('unreachable'))
  expect((await opened).route).toBe(route)
  expect(connect).toHaveBeenCalledTimes(relays)
  expect(relay.openStream).toHaveBeenCalledOnce()
})

it('does not retry a direct upgrade without a relay session', async () => {
  vi.useFakeTimers()
  const relay = carrier()
  const upgrade = vi.fn().mockRejectedValue(new Error('offline'))
  const connections = new DaemonConnections(async () => relay, upgrade, () => true)
  await connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(10_000)
  expect(upgrade).toHaveBeenCalledOnce()
  relay.retire()
  await vi.advanceTimersByTimeAsync(30_000)
  expect(upgrade).toHaveBeenCalledOnce()
})

it('surfaces TARGET_CHANGED as a distinct regrant error', async () => {
  const connections = new DaemonConnections()
  events.openRelayStream.mockRejectedValue(new MuxError(ErrorCode.REFUSED_STREAM, 'TARGET_CHANGED'))
  await expect(connections.openStream(target, 'file', params, 2, undefined, events)).rejects.toBeInstanceOf(TargetChangedError)
  expect(connections.getRoute(target.environmentId)).toBe('Idle')
})

function pair(left: MuxSessionOptions, right: MuxSessionOptions) {
  const a = new MuxSession({ send: bytes => { queueMicrotask(() => b.receive(bytes)) }, close() {} }, left)
  const b = new MuxSession({ send: bytes => { queueMicrotask(() => a.receive(bytes)) }, close() {} }, right)
  return [a, b] as const
}

it('encodes RelayOpen and establishes nested Noise with the tab key and empty AUTH', async () => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
  let daemon: MuxSession | undefined
  const authenticate = vi.fn(() => params)
  const [client, studio] = pair({ profile: 'plaintext', initiator: true }, {
    profile: 'plaintext', initiator: false,
    onStream(relay) {
      expect(relay.type).toBe('relay')
      expect(relay.priority).toBe(1)
      expect(fromBinary(RelayOpenSchema, relay.params)).toMatchObject({ environmentId: 9007199254740993n, daemonInstanceId: 'instance' })
      relay.accept()
      daemon = new MuxSession({ send: bytes => relay.write(bytes), close: () => relay.reset() }, {
        profile: 'noise', initiator: false, staticPrivateKey: key, authenticate,
        onStream(stream) { stream.accept(); void stream.closeWrite() },
      })
      const session = daemon
      void (async () => { for await (const bytes of relay) session.receive(bytes) })().catch(() => session.close())
    },
  })
  try {
    await client.ready
    events.openRelayStream.mockImplementation(async bytes => {
      const relay = client.openStream('relay', bytes, 1)
      await relay.accepted
      return relay
    })
    const connections = new DaemonConnections(undefined, undefined, () => false)
    const { stream, route } = await connections.openStream(target, 'file', params, 2, undefined, events)
    expect(route).toBe('Relay')
    await stream.accepted
    expect(authenticate).toHaveBeenCalledWith(params, Uint8Array.from(
      atob(relayPublicKey.replaceAll('-', '+').replaceAll('_', '/') + '='), c => c.charCodeAt(0)))
    await stream.closeWrite()
  } finally {
    daemon?.close()
    studio.close()
    client.close()
  }
})

/** Connects through a real relay stream to a real Daemon session that serves one empty reply per stream. */
async function relayed() {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
  let reading = Promise.resolve()
  let resume = () => {}
  const incoming = deferred<{ relay: MuxIncomingStream; daemon: MuxSession; ended: Promise<void> }>()
  const [client, studio] = pair({ profile: 'plaintext', initiator: true }, {
    profile: 'plaintext', initiator: false,
    onStream(relay) {
      relay.accept()
      const daemon = new MuxSession({
        send: bytes => relay.write(bytes),
        end: () => { void relay.closeWrite() },
        close: () => relay.reset(),
      }, {
        profile: 'noise', initiator: false, staticPrivateKey: key, authenticate: () => params,
        onStream(stream) { stream.accept(); void stream.closeWrite() },
      })
      const ended = (async () => {
        for await (const bytes of relay) {
          await reading
          daemon.receive(bytes)
        }
      })()
      void ended.catch(() => {})
      incoming.resolve({ relay, daemon, ended })
    },
  })
  const carried = deferred<void>()
  events.openRelayStream.mockImplementation(async bytes => {
    const relay = client.openStream('relay', bytes, 1)
    void relay.closed.then(carried.resolve)
    await relay.accepted
    return relay
  })
  const released = vi.fn()
  void carried.promise.then(released)
  const connections = new DaemonConnections(undefined, undefined, () => false)
  const { stream } = await connections.openStream(target, 'file', params, 2, undefined, events)
  await stream.accepted
  return {
    ...await incoming.promise, stream, released,
    pause() { ({ promise: reading, resolve: resume } = deferred<void>()) },
    resume() { resume() },
    close() { studio.close(); client.close() },
  }
}

it('ends an idle relay with FIN so a slow Daemon still reads its last records', async () => {
  const connection = await relayed()
  try {
    await connection.stream.closeWrite()
    await vi.advanceTimersByTimeAsync(59_999)
    connection.pause()
    await vi.advanceTimersByTimeAsync(1)
    connection.resume()
    await expect(connection.ended).resolves.toBeUndefined()
    await connection.daemon.draining
    expect(connection.released).not.toHaveBeenCalled()
    await connection.relay.closeWrite()
    await vi.advanceTimersByTimeAsync(0)
    expect(connection.released).toHaveBeenCalledOnce()
  } finally {
    connection.close()
  }
})

it('resets a drained relay that the Daemon keeps open for 30 seconds', async () => {
  const connection = await relayed()
  try {
    await connection.stream.closeWrite()
    await vi.advanceTimersByTimeAsync(60_000)
    await connection.ended
    await vi.advanceTimersByTimeAsync(29_999)
    expect(connection.released).not.toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(1)
    expect(connection.released).toHaveBeenCalledOnce()
    await expect(connection.relay.write(Uint8Array.of(1))).rejects.toMatchObject({ code: ErrorCode.CANCEL })
  } finally {
    connection.close()
  }
})

it('answers the end of a relay the Daemon retired with FIN', async () => {
  const connection = await relayed()
  try {
    connection.daemon.goAway()
    await connection.stream.closeWrite()
    await expect(connection.ended).resolves.toBeUndefined()
    await vi.advanceTimersByTimeAsync(0)
    expect(connection.released).toHaveBeenCalledOnce()
  } finally {
    connection.close()
  }
})

it('closeAll closes active Relay and P2P sessions, cancels in-flight connects and upgrades, and allows fresh connects afterward', async () => {
  vi.useFakeTimers()
  const targetB = { ...target, environmentId: 'env-b', daemonInstanceId: 'instance-b' }
  const relayA = carrier()
  const directA = carrier()
  const lateDirect = carrier()
  const pendingConnect = deferred<ReturnType<typeof carrier>>()
  const pendingUpgrade = deferred<ReturnType<typeof carrier>>()
  let pendingConnectSignal: AbortSignal | undefined
  let pendingUpgradeSignal: AbortSignal | undefined
  const replacementA = carrier()
  const connect = vi.fn((t: DaemonTarget, _events: DaemonEvents, signal: AbortSignal) => {
    if (t.daemonInstanceId === target.daemonInstanceId) {
      return connect.mock.calls.filter(([arg]) => arg.daemonInstanceId === target.daemonInstanceId).length === 1
        ? Promise.resolve(relayA)
        : Promise.resolve(replacementA)
    }
    pendingConnectSignal = signal
    return pendingConnect.promise
  })
  const upgrade = vi.fn((_t: DaemonTarget, _events: DaemonEvents, signal: AbortSignal) => {
    pendingUpgradeSignal = signal
    return upgrade.mock.calls.length === 1 ? Promise.resolve(directA) : pendingUpgrade.promise
  })
  const connections = new DaemonConnections(connect, upgrade, () => true)
  const routeNotifications = vi.fn()
  connections.subscribe(routeNotifications)

  // Establish an active P2P session on target A and start an in-flight connect on target B.
  await connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(0)
  expect(connections.getRoute(target.environmentId)).toBe('P2P')

  // Trigger a second relay + pending upgrade on target C so an in-flight upgrade is also active.
  const targetC = { ...target, environmentId: 'env-c', daemonInstanceId: 'instance-c' }
  const relayC = carrier()
  connect.mockImplementation((t, _events, signal) => {
    if (t.daemonInstanceId === targetC.daemonInstanceId) return Promise.resolve(relayC)
    if (t.daemonInstanceId === targetB.daemonInstanceId) {
      pendingConnectSignal = signal
      return pendingConnect.promise
    }
    return Promise.resolve(replacementA)
  })
  await connections.openStream(targetC, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(0)
  const inflightB = connections.openStream(targetB, 'file', params, 2, undefined, events)
  inflightB.catch(() => {})

  routeNotifications.mockClear()
  connections.closeAll()

  expect(directA.close).toHaveBeenCalledOnce()
  expect(relayC.close).toHaveBeenCalledOnce()
  expect(pendingConnectSignal?.aborted).toBe(true)
  expect(pendingUpgradeSignal?.aborted).toBe(true)
  expect(connections.getRoute(target.environmentId)).toBe('Idle')
  expect(connections.getRoute(targetB.environmentId)).toBe('Idle')
  expect(connections.getRoute(targetC.environmentId)).toBe('Idle')
  expect(routeNotifications).toHaveBeenCalledOnce()
  await expect(inflightB).rejects.toThrow()

  // A late resolved upgrade carrier must be closed immediately and must not resurrect routes or retry timers.
  pendingUpgrade.resolve(lateDirect)
  await vi.advanceTimersByTimeAsync(60_000)
  expect(lateDirect.close).toHaveBeenCalledOnce()
  expect(connections.getRoute(targetC.environmentId)).toBe('Idle')
  expect(upgrade).toHaveBeenCalledTimes(2)

  // Fresh openStream after closeAll establishes a brand new connection cleanly.
  const reopened = await connections.openStream({ ...target, p2p: null }, 'file', params, 2, undefined, events)
  expect(reopened.route).toBe('Relay')
  expect(connections.getRoute(target.environmentId)).toBe('Relay')
})
