import { fromBinary } from '@bufbuild/protobuf'
import { x25519 } from '@noble/curves/ed25519.js'
import { afterEach, expect, it, vi } from 'vitest'
import { RelayOpenSchema } from '@/shared/api/generated/control_pb'
import { DaemonConnections, RegrantRequiredError } from './daemon-connections'
import { ErrorCode } from './frame'
import { relayPublicKey } from './relay'
import { MuxError, MuxSession, type MuxSessionOptions } from './session'

const key = Uint8Array.from({ length: 32 }, (_, index) => 200 - index)
const target = {
  environmentId: 'environment', daemonInstanceId: 'instance',
  daemonPublicKey: btoa(String.fromCharCode(...x25519.getPublicKey(key))).replaceAll('+', '-').replaceAll('/', '_').replace(/=$/, ''),
  p2p: { stunUrls: [] },
}
const params = new Uint8Array()
const events = { openRelayStream: vi.fn(), exchangeP2pOffer: vi.fn() }

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(yes => { resolve = yes })
  return { promise, resolve }
}

function carrier() {
  const ended = deferred<MuxError>()
  const streams: Array<() => void> = []
  return {
    closed: ended.promise,
    goAway: vi.fn(),
    close: vi.fn(() => ended.resolve(new MuxError(ErrorCode.STREAM_CLOSED, 'closed'))),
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
  const connections = new DaemonConnections(connect, async () => direct, () => true)
  await connections.openStream(target, 'file', params, 2, undefined, events)
  await vi.advanceTimersByTimeAsync(0)
  expect(connections.getRoute(target.environmentId)).toBe('P2P')
  const opened = await connections.openStream({ ...target, p2p: null }, 'file', params, 2, undefined, events)
  expect(opened.route).toBe('Relay')
  expect(direct.goAway).toHaveBeenCalledOnce()
  expect(direct.openStream).not.toHaveBeenCalled()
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

it('surfaces TARGET_CHANGED so the caller can re-request a grant', async () => {
  const connections = new DaemonConnections()
  events.openRelayStream.mockRejectedValue(new MuxError(ErrorCode.REFUSED_STREAM, 'TARGET_CHANGED'))
  await expect(connections.openStream(target, 'file', params, 2, undefined, events)).rejects.toBeInstanceOf(RegrantRequiredError)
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
      expect(fromBinary(RelayOpenSchema, relay.params)).toMatchObject({ environmentId: 'environment', daemonInstanceId: 'instance' })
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
