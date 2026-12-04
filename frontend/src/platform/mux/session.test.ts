import { x25519 } from '@noble/curves/ed25519.js'
import { afterEach, expect, it, vi } from 'vitest'
import { decodeFrame, encodeFrame, encodeRecord, ErrorCode, FrameType } from './frame'
import type { Frame } from './frame'
import { NoiseHandshake } from './noise'
import { MuxSession } from './session'
import type { MuxClock, MuxIncomingStream, MuxSessionOptions } from './session'

class Clock implements MuxClock {
  time = 0
  private readonly timers = new Map<() => void, number>()

  now = () => this.time
  schedule(delay: number, callback: () => void) {
    this.timers.set(callback, this.time + delay)
    return () => { this.timers.delete(callback) }
  }

  advance(ms: number) {
    const target = this.time + ms
    for (;;) {
      const next = [...this.timers].sort((a, b) => a[1] - b[1])[0]
      if (!next || next[1] > target) break
      const [callback, time] = next
      this.time = time
      this.timers.delete(callback)
      callback()
    }
    this.time = target
  }
}

const finishMicrotasks = () => new Promise<void>(resolve => setTimeout(resolve, 0))
const bytes = (...values: number[]) => Uint8Array.of(...values)
const empty = bytes()
const open = (id: number): Frame => ({ type: FrameType.OPEN, flags: 0, priority: 1, streamId: id, payload: bytes(1, 120) })
const record = (message: Frame) => encodeRecord(encodeFrame(message))
const fromRecord = (value: Uint8Array) => decodeFrame(value.subarray(2))
const increment = 0x7fff_ffff
const uint32 = (value: number) => bytes(value >>> 24, value >>> 16, value >>> 8, value)
const codeAt = (payload: Uint8Array, index: number) => new DataView(payload.buffer, payload.byteOffset).getUint32(index)
const sessions: MuxSession[] = []

afterEach(() => {
  sessions.splice(0).forEach(session => session.close())
  vi.unstubAllGlobals()
})

function endpoint(options: MuxSessionOptions, deliver?: (value: Uint8Array) => void | Promise<void>) {
  const sent: Uint8Array[] = []
  const close = vi.fn()
  const session = new MuxSession({ send(value) { sent.push(value); return deliver?.(value) }, close },
    { clock: new Clock(), ...options })
  sessions.push(session)
  return { sent, close, session, frames: () => sent.map(fromRecord) }
}

function pair(onStream: (stream: MuxIncomingStream) => void, options: { clock?: Clock; block?: () => Promise<void> } = {}) {
  const received: MuxIncomingStream[] = []
  const client = endpoint({ profile: 'plaintext', initiator: true, clock: options.clock, onStream(stream) {
    received.push(stream)
    stream.accept()
  } }, value => { server.session.receive(value); return options.block?.() })
  const server = endpoint({ profile: 'plaintext', initiator: false, clock: options.clock, onStream },
    value => client.session.receive(value))
  return { client, server, received }
}

it('assigns odd and even IDs and accepts optimistic DATA only after the stream is accepted', async () => {
  const incoming: MuxIncomingStream[] = []
  const { client, server, received } = pair(stream => incoming.push(stream))
  const first = client.session.openStream('events', bytes(5), 2)
  const second = client.session.openStream('other')
  const reverse = server.session.openStream('back')
  expect([first.id, second.id, reverse.id, server.session.openStream('next').id]).toEqual([1, 3, 2, 4])
  await first.write(bytes(7))
  expect(client.frames().map(({ type }) => type)).toEqual([
    FrameType.OPEN, FrameType.OPEN, FrameType.OPEN_ACK, FrameType.OPEN_ACK, FrameType.DATA,
  ])
  expect(received.map(stream => stream.id)).toEqual([2, 4])
  expect(incoming[0]).toMatchObject({ type: 'events', params: bytes(5), priority: 2 })
  const read = incoming[0][Symbol.asyncIterator]().next()
  incoming[0].accept(bytes(9))
  expect(await first.accepted).toEqual(bytes(9))
  expect(await read).toEqual({ value: bytes(7), done: false })
  const discarded = incoming[1][Symbol.asyncIterator]().next()
  const readError = expect(discarded).rejects.toMatchObject({ code: ErrorCode.REFUSED_STREAM })
  await second.write(bytes(8))
  incoming[1].reset(ErrorCode.REFUSED_STREAM, 'not accepted')
  await readError
  await expect(second.accepted).rejects.toMatchObject({ code: ErrorCode.REFUSED_STREAM, message: 'not accepted' })
  expect(server.close).not.toHaveBeenCalled()
})

it.each([
  [open(2)],
  [open(3), open(1)],
  [open(3), { ...open(1), type: FrameType.FIN, priority: 0, payload: empty }],
])('treats wrong parity, decreasing OPENs, and frames for skipped IDs as protocol errors', async (...messages) => {
  const peer = endpoint({ profile: 'plaintext', initiator: false })
  messages.forEach(message => peer.session.receive(record(message)))
  expect(await peer.session.closed).toMatchObject({ code: ErrorCode.PROTOCOL_ERROR })
  expect(peer.frames()).toMatchObject([{ type: FrameType.GOAWAY }])
})

it('preserves DATA before FIN, permits replies after a peer FIN, and unblocks pending I/O on RST', async () => {
  const incoming: MuxIncomingStream[] = []
  const { client } = pair(stream => { stream.accept(); incoming.push(stream) })
  const stream = client.session.openStream('events')
  const write = stream.write(bytes(5))
  await stream.closeWrite()
  await write
  const read = incoming[0][Symbol.asyncIterator]()
  expect(await read.next()).toMatchObject({ value: bytes(5), done: false })
  expect(await read.next()).toMatchObject({ done: true })
  await incoming[0].write(bytes(8))
  await incoming[0].closeWrite()
  const response = stream[Symbol.asyncIterator]()
  expect(await response.next()).toMatchObject({ value: bytes(8), done: false })
  expect(await response.next()).toMatchObject({ done: true })

  const next = client.session.openStream('events')
  await next.accepted
  const pending = next[Symbol.asyncIterator]().next()
  const rejected = expect(pending).rejects.toMatchObject({ code: ErrorCode.CANCEL })
  incoming[1].reset()
  await rejected
})

it('limits peer streams to 128 and releases slots on close', async () => {
  const incoming: MuxIncomingStream[] = []
  const { client, server } = pair(stream => { stream.accept(); incoming.push(stream) })
  const admitted = Array.from({ length: 128 }, () => client.session.openStream('events'))
  await Promise.all(admitted.map(stream => stream.accepted))
  await expect(client.session.openStream('events').accepted).rejects.toMatchObject({ code: ErrorCode.TOO_MANY_STREAMS })
  incoming[0].reset()
  await finishMicrotasks()
  await client.session.openStream('events').accepted
  expect(incoming).toHaveLength(129)
  expect(server.close).not.toHaveBeenCalled()
})

it('replenishes the active stream only when read, and lets a fast stream bypass the slow one', async () => {
  const incoming: MuxIncomingStream[] = []
  const { client, server } = pair(stream => { stream.accept(); incoming.push(stream) })
  const slow = client.session.openStream('slow', empty, 0)
  const fast = client.session.openStream('fast', empty, 2)
  let completed = false
  const slowWrite = slow.write(new Uint8Array(262_145)).then(() => { completed = true })
  await fast.write(bytes(4))
  expect(completed).toBe(false)
  expect(client.frames().filter(f => f.type === FrameType.DATA && f.streamId === slow.id)).toHaveLength(16)
  expect(server.frames().filter(f => f.type === FrameType.WINDOW_UPDATE).every(f => f.streamId === 0)).toBe(true)
  const read = incoming[0][Symbol.asyncIterator]()
  expect((await read.next()).value).toHaveLength(16_384)
  await slowWrite
  expect(server.frames()).toContainEqual(expect.objectContaining({ type: FrameType.WINDOW_UPDATE, streamId: slow.id }))
})

it('gates aggregate outbound DATA on the connection window, regardless of stream credit', async () => {
  const sender = endpoint({ profile: 'plaintext', initiator: true })
  const streams = Array.from({ length: 5 }, () => sender.session.openStream('events'))
  const writes = streams.map(stream => stream.write(new Uint8Array(262_144)))
  await finishMicrotasks()
  const dataBytes = () => sender.frames().filter(f => f.type === FrameType.DATA).reduce((sum, f) => sum + f.payload.length, 0)
  expect(dataBytes()).toBe(1_048_576)
  sender.session.receive(record({ ...open(0), type: FrameType.WINDOW_UPDATE, priority: 0, payload: uint32(262_144) }))
  await Promise.all(writes)
  expect(dataBytes()).toBe(1_310_720)
})

it.each([0, 1])('detects peer WINDOW_UPDATE overflow for target %i', async streamId => {
  const peer = endpoint({ profile: 'plaintext', initiator: false, onStream: stream => stream.accept() })
  peer.session.receive(record(open(1)))
  peer.session.receive(record({ ...open(streamId), type: FrameType.WINDOW_UPDATE, priority: 0, payload: uint32(increment) }))
  expect(await peer.session.closed).toMatchObject({ code: ErrorCode.FLOW_CONTROL_ERROR })
})

it.each([false, true])('enforces receive windows before advertised credit, discard=%s', async discard => {
  const peer = endpoint({ profile: 'plaintext', initiator: false, onStream: stream => {
    if (discard) stream.reset()
    else stream.accept()
  } })
  peer.session.receive(record(open(1)))
  const data = record({ ...open(1), type: FrameType.DATA, payload: new Uint8Array(16_384) })
  // Discarded DATA bypasses the stream window but still consumes connection credit.
  const allowed = discard ? 64 : 16
  for (let i = 0; i < allowed; i++) peer.session.receive(data)
  expect(peer.close).not.toHaveBeenCalled()
  peer.session.receive(data)
  expect(await peer.session.closed).toMatchObject({ code: ErrorCode.FLOW_CONTROL_ERROR })
})

it('sends control before DATA on carrier drain, then schedules priorities and round-robins equal priorities', async () => {
  let release!: () => void
  const blocked = new Promise<void>(resolve => { release = resolve })
  const sender = endpoint({ profile: 'plaintext', initiator: true }, () => blocked)
  const bulk = sender.session.openStream('bulk', empty, 2)
  const first = sender.session.openStream('first', empty, 1)
  const second = sender.session.openStream('second', empty, 1)
  const writes = [bulk.write(bytes(9)), first.write(new Uint8Array(16_385)), second.write(new Uint8Array(16_385))]
  await finishMicrotasks()
  expect(sender.frames().map(f => f.type)).toEqual([FrameType.OPEN])
  const payload = new Uint8Array(8).fill(3)
  sender.session.receive(record({ type: FrameType.PING, flags: 0, priority: 0, streamId: 0, payload }))
  release()
  await Promise.all(writes)
  expect(sender.frames().slice(0, 4).map(f => f.type)).toEqual([FrameType.OPEN, FrameType.OPEN, FrameType.OPEN, FrameType.PING])
  expect(sender.frames()[3]).toMatchObject({ flags: 1, payload })
  expect(sender.frames().slice(4).map(f => f.streamId)).toEqual([first.id, second.id, first.id, second.id, bulk.id])
})

it('closes instead of growing the control queue while the carrier is stalled', async () => {
  const sender = endpoint({ profile: 'plaintext', initiator: true })
  for (let i = 0; i < 1025; i++) sender.session.openStream('events')
  expect(await sender.session.closed).toMatchObject({ code: ErrorCode.INTERNAL_ERROR })
  expect(sender.sent).toHaveLength(0)
})

it('pings at 15 seconds idle and closes after 45 seconds without a received frame', async () => {
  const clock = new Clock()
  const peer = endpoint({ profile: 'plaintext', initiator: true, clock })
  clock.advance(14_999)
  expect(peer.sent).toHaveLength(0)
  clock.advance(1)
  await finishMicrotasks()
  expect(peer.frames()).toMatchObject([{ type: FrameType.PING, flags: 0, streamId: 0 }])
  clock.advance(29_999)
  await finishMicrotasks()
  expect(peer.close).not.toHaveBeenCalled()
  clock.advance(1)
  expect(await peer.session.closed).toMatchObject({ code: ErrorCode.TIMEOUT })
})

it('GOAWAY refuses streams past its last accepted ID, lets earlier streams drain, and caps the drain at 30s', async () => {
  const clock = new Clock()
  const { client, server } = pair(stream => { if (stream.id === 1) stream.accept() }, { clock })
  const accepted = client.session.openStream('accepted')
  const refused = client.session.openStream('pending')
  await accepted.accepted
  await finishMicrotasks()
  server.session.goAway()
  await expect(refused.accepted).rejects.toMatchObject({ code: ErrorCode.REFUSED_STREAM })
  expect(codeAt(server.frames().find(f => f.type === FrameType.GOAWAY)!.payload, 0)).toBe(1)
  expect(() => client.session.openStream('new')).toThrow()
  expect(() => server.session.openStream('new')).toThrow()
  await accepted.write(bytes(3))
  clock.advance(29_999)
  expect(server.close).not.toHaveBeenCalled()
  clock.advance(1)
  expect(await server.session.closed).toMatchObject({ code: ErrorCode.NO_ERROR })
})

const initiatorKey = new Uint8Array(32).fill(1)
const responderKey = new Uint8Array(32).fill(2)
const noiseClient = {
  profile: 'noise', initiator: true, staticPrivateKey: initiatorKey,
  remoteStaticPublicKey: x25519.getPublicKey(responderKey), auth: bytes(17),
} as const
const noiseServer = { profile: 'noise', initiator: false, staticPrivateKey: responderKey } as const

it('negotiates Noise without subtle and sends the largest legal encrypted record after AUTH_ACK', async () => {
  vi.stubGlobal('crypto', { getRandomValues: crypto.getRandomValues.bind(crypto) })
  const authenticate = vi.fn(() => bytes(18))
  const onStream = vi.fn((stream: MuxIncomingStream) => stream.accept())
  const client = endpoint(noiseClient, value => {
    server.session.receive(value.subarray(0, 1))
    server.session.receive(value.subarray(1))
  })
  const server = endpoint({ ...noiseServer, authenticate, onStream }, value => client.session.receive(value))
  expect(() => client.session.openStream('early')).toThrow()
  expect(() => server.session.openStream('early')).toThrow()
  expect(await client.session.ready).toEqual(bytes(18))
  expect(authenticate).toHaveBeenCalledWith(bytes(17), x25519.getPublicKey(initiatorKey))
  expect(client.sent[0]).toHaveLength(2 + 96)
  expect(server.sent[0]).toHaveLength(2 + 48)
  const params = new Uint8Array(65_535 - 16 - 12 - 6).fill(7) // length byte + "relay"
  expect(() => client.session.openStream('relay', new Uint8Array(params.length + 1))).toThrow(RangeError)
  await client.session.openStream('relay', params).accepted
  expect(client.sent[2]).toHaveLength(2 + 65_535)
  expect(onStream).toHaveBeenCalledOnce()
  expect(onStream.mock.calls[0][0].params).toEqual(params)

  const damaged = client.sent[2].slice(0, 64)
  new DataView(damaged.buffer).setUint16(0, damaged.length - 2)
  // A record with an invalid tag closes the carrier without a protocol response.
  server.sent.length = 0
  server.session.receive(damaged)
  expect(await server.session.closed).toMatchObject({ code: ErrorCode.PROTOCOL_ERROR })
  expect(server.sent).toHaveLength(0)
})

it('rejects a peer OPEN before AUTH_ACK and a valid IK message carrying a handshake payload', async () => {
  const authenticate = vi.fn(() => bytes(18))
  const attempt = endpoint({ ...noiseServer, authenticate })
  const nonEmpty = new NoiseHandshake(noiseClient)
  attempt.session.receive(encodeRecord(nonEmpty.writeMessage(bytes(1))))
  expect(await attempt.session.closed).toMatchObject({ code: ErrorCode.PROTOCOL_ERROR })
  expect(attempt.sent).toHaveLength(0)

  const server = endpoint({ ...noiseServer, authenticate })
  const initiator = new NoiseHandshake(noiseClient)
  server.session.receive(encodeRecord(initiator.writeMessage()))
  await finishMicrotasks()
  initiator.readMessage(server.sent[0].subarray(2))
  const noise = initiator.split()
  server.session.receive(encodeRecord(noise.encrypt(encodeFrame(open(1)))))
  expect(await server.session.closed).toMatchObject({ code: ErrorCode.PROTOCOL_ERROR })
  expect(decodeFrame(noise.decrypt(server.sent[1].subarray(2))).type).toBe(FrameType.GOAWAY)
  expect(authenticate).not.toHaveBeenCalled()
})

it('sends UNAUTHORIZED for a rejected AUTH and expires a stalled authentication or handshake at 10s', async () => {
  const rejectingClient = endpoint(noiseClient, value => rejected.session.receive(value))
  const rejected = endpoint({ ...noiseServer, authenticate: () => null }, value => rejectingClient.session.receive(value))
  await expect(rejectingClient.session.ready).rejects.toMatchObject({ code: ErrorCode.UNAUTHORIZED })

  const clock = new Clock()
  const stalledClient = endpoint({ ...noiseClient, clock }, value => stalled.session.receive(value))
  const pendingAuth = vi.fn(() => new Promise<Uint8Array>(() => {}))
  const stalled = endpoint({ ...noiseServer, clock, authenticate: pendingAuth }, value => stalledClient.session.receive(value))
  const silent = endpoint({ ...noiseClient, clock })
  await finishMicrotasks()
  expect(pendingAuth).toHaveBeenCalledOnce()
  clock.advance(9_999)
  expect(stalled.close).not.toHaveBeenCalled()
  expect(silent.close).not.toHaveBeenCalled()
  clock.advance(1)
  await expect(stalled.session.ready).rejects.toMatchObject({ code: ErrorCode.TIMEOUT })
  await expect(stalledClient.session.ready).rejects.toMatchObject({ code: ErrorCode.TIMEOUT })
  await expect(silent.session.ready).rejects.toMatchObject({ code: ErrorCode.TIMEOUT })
})
