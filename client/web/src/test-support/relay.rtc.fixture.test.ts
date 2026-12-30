import { create, toBinary } from '@bufbuild/protobuf'
import { afterEach, expect, it, vi } from 'vitest'
import { ApplicationEventManager } from '@/platform/app-events/manager'
import { relayPublicKey } from '@/platform/mux/relay'
import type { DaemonConnections } from '@/platform/mux/daemon-connections'
import { FileReplySchema } from '@/shared/api/generated/file_pb'
import { probeRtc } from './relay.rtc.fixture'

// Keep the real pool and upload path, replacing only the transports and Studio calls.
const pools: DaemonConnections[] = []
let transports: ConstructorParameters<typeof DaemonConnections>
vi.mock(import('@/platform/mux/daemon-connections'), async importOriginal => {
  const actual = await importOriginal()
  return { ...actual, DaemonConnections: class extends actual.DaemonConnections {
    constructor() {
      super(...transports)
      pools.push(this)
    }
  } }
})

const send = toBinary(FileReplySchema, create(FileReplySchema, { status: 'SEND' }))

function carrier(accepted = Promise.resolve(send)) {
  let finish!: () => void
  const closed = new Promise<void>(resolve => { finish = resolve })
  return {
    draining: new Promise<never>(() => {}), closed: new Promise<never>(() => {}),
    close: vi.fn(finish), goAway: vi.fn(),
    openStream: () => ({
      id: 1, type: 'file', priority: 2, closed,
      accepted,
      async write() {}, async closeWrite() {}, reset: finish,
      async *[Symbol.asyncIterator]() {
        const reply = toBinary(FileReplySchema, create(FileReplySchema, { status: 'COMPLETE', receiptId: 1n }))
        const bytes = new Uint8Array(4 + reply.length)
        new DataView(bytes.buffer).setUint32(0, reply.length)
        bytes.set(reply, 4)
        yield bytes
        finish()
      },
    }),
  }
}

afterEach(() => {
  for (const pool of pools.splice(0)) pool.closeAll()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

it.each([true, false])('releases the RTC probe pool before returning (upgrade completes: %s)', async completes => {
  vi.useFakeTimers()
  vi.stubGlobal('RTCPeerConnection', class {})
  let refuse!: (error: Error) => void
  const acceptance = new Promise<typeof send>((resolve, reject) => {
    if (completes) resolve(send)
    refuse = reject
  })
  const relay = carrier(acceptance)
  const direct = carrier()
  const negotiate = vi.fn(async (signal: AbortSignal) => {
    if (completes) return direct
    refuse(new Error('warmup refused during negotiation'))
    return new Promise<never>((_, reject) => {
      signal.addEventListener('abort', () => reject(signal.reason), { once: true })
    })
  })
  transports = [async () => relay, (_, __, signal) => negotiate(signal)]
  const manager = ApplicationEventManager.prototype
  vi.spyOn(manager, 'connect').mockImplementation(() => {})
  vi.spyOn(manager, 'subscribeIdentity').mockImplementation(listener => {
    listener({ eventNodeId: crypto.randomUUID(), connectionId: crypto.randomUUID(), heartbeatIntervalMillis: '1000' })
    return vi.fn()
  })
  vi.spyOn(manager, 'requestFileGrant').mockResolvedValue({
    environmentId: '2', daemonInstanceId: crypto.randomUUID(), daemonPublicKey: relayPublicKey, p2p: { stunUrls: [] },
  })
  const probe = probeRtc({
    mode: 'upload', environmentId: '2', chatSpaceId: '1', cwd: '/project',
    operationId: crypto.randomUUID(), createKey: crypto.randomUUID(),
  }, 'direct')
  const result = completes ? expect(probe).resolves.toMatchObject({ route: 'P2P', results: 2 })
    : expect(probe).rejects.toThrow('warmup refused during negotiation')
  await vi.advanceTimersByTimeAsync(50)
  await result
  expect(pools.map(pool => pool.getRoute('2'))).toEqual(['Idle'])
  expect(negotiate.mock.calls[0]?.[0].aborted).toBe(true)
  expect(direct.close).toHaveBeenCalledTimes(completes ? 1 : 0)
  expect(relay.close).toHaveBeenCalledTimes(1)
  expect(vi.getTimerCount()).toBe(0)
  await vi.advanceTimersByTimeAsync(60_000)
  expect(negotiate).toHaveBeenCalledTimes(1)
})
