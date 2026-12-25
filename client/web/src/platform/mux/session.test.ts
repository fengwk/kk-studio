import { x25519 } from '@noble/curves/ed25519.js'
import { afterEach, expect, it, vi } from 'vitest'
import { decodeFrame, encodeFrame, encodeRecord, ErrorCode, FrameType, MAX_DATA_PAYLOAD_SIZE } from './frame'
import type { Frame } from './frame'
import { NoiseHandshake } from './noise'
import { MuxError, MuxSession } from './session'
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
const maxWindow = 0x7fff_ffff
const control = (type: FrameType, id: number, payload = empty): Frame => ({
  type, streamId: id, flags: 0, priority: 0, payload,
})
const uint32 = (value: number) => bytes(value >>> 24, value >>> 16, value >>> 8, value)
const codeAt = (payload: Uint8Array, index: number) => new DataView(payload.buffer, payload.byteOffset).getUint32(index)
const sessions: MuxSession[] = []

afterEach(() => {
  sessions.splice(0).forEach(session => session.close())
  vi.unstubAllGlobals()
})

function endpoint(options: MuxSessionOptions, deliver?: (value: Uint8Array) => void | Promise<void>) {
  const sent: Uint8Array[] = []
  const end = vi.fn()
  const close = vi.fn()
  const session = new MuxSession({ send(value) { sent.push(value); return deliver?.(value) }, end, close },
    { clock: new Clock(), ...options })
  sessions.push(session)
  return { sent, end, close, session, frames: () => sent.map(fromRecord) }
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
  const fourth = server.session.openStream('next')
  expect([first.id, second.id, reverse.id, fourth.id]).toEqual([0, 0, 0, 0])
  await first.write(bytes(7))
  expect([first.id, second.id, reverse.id, fourth.id]).toEqual([1, 3, 2, 4])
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
  { scenario: 'wrong parity', messages: [open(2)] },
  { scenario: 'skipped initial ID', messages: [open(3)] },
  { scenario: 'skipped next ID', messages: [open(1), open(5)] },
  { scenario: 'reused ID', messages: [open(1), open(3), open(1)] },
  { scenario: 'future peer stream', messages: [open(1), control(FrameType.FIN, 3)] },
  { scenario: 'future local stream', messages: [open(1), control(FrameType.OPEN_ACK, 2)] },
])('rejects $scenario as PROTOCOL_ERROR', async ({ messages }) => {
  const peer = endpoint({ profile: 'plaintext', initiator: false })
  messages.forEach(message => peer.session.receive(record(message)))
  expect(await peer.session.closed).toMatchObject({ code: ErrorCode.PROTOCOL_ERROR })
  expect(peer.frames()).toMatchObject([{ type: FrameType.GOAWAY }])
})

it('allocates IDs on submission and skips a cancelled queued OPEN without creating a gap', async () => {
  let release!: () => void
  const blocked = new Promise<void>(resolve => { release = resolve })
  const peer = endpoint({ profile: 'plaintext', initiator: true }, () => blocked)
  const first = peer.session.openStream('first')
  await finishMicrotasks()
  const cancelled = peer.session.openStream('cancelled')
  const next = peer.session.openStream('next')
  expect([first.id, cancelled.id, next.id]).toEqual([1, 0, 0])
  cancelled.reset()
  await expect(cancelled.accepted).rejects.toMatchObject({ code: ErrorCode.CANCEL })
  release()
  await next.write(bytes(7))
  expect(next.id).toBe(3)
  expect(peer.frames().map(f => [f.type, f.streamId])).toEqual([
    [FrameType.OPEN, 1], [FrameType.OPEN, 3], [FrameType.DATA, 3],
  ])
})

it('rejects invalid outgoing OPEN names without allocating a stream ID', async () => {
  const peer = endpoint({ profile: 'plaintext', initiator: true })
  for (const name of ['', 'a b', 'A', 'é', 'file\n', 'a'.repeat(33)]) {
    expect(() => peer.session.openStream(name)).toThrow(TypeError)
  }
  const stream = peer.session.openStream('0-a'.padEnd(32, '-'))
  await stream.write(bytes(7))
  expect(peer.frames()[0]).toMatchObject({ type: FrameType.OPEN, streamId: 1 })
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

it('limits local streams to 128 including queued OPENs, and reuses slots but not IDs', async () => {
  const sender = endpoint({ profile: 'plaintext', initiator: false })
  const queued = Array.from({ length: 128 }, () => sender.session.openStream('events'))
  const overflow = expect.objectContaining({ code: ErrorCode.TOO_MANY_STREAMS })
  expect(() => sender.session.openStream('events')).toThrow(overflow)
  queued[0].reset()
  const replacement = sender.session.openStream('events')
  await replacement.write(bytes(1))
  expect(sender.frames()[0].streamId).toBe(2)
  expect(replacement.id).toBe(256)
  expect(() => sender.session.openStream('events')).toThrow(overflow)
  sender.session.receive(record(control(FrameType.RST, 2, uint32(ErrorCode.CANCEL))))
  const next = sender.session.openStream('events')
  await next.write(bytes(1))
  expect(next.id).toBe(258)
})

it('refuses a peer exceeding its separate 128-stream limit and releases its slots on RST', async () => {
  const incoming: MuxIncomingStream[] = []
  const server = endpoint({ profile: 'plaintext', initiator: false, onStream: stream => { incoming.push(stream) } })
  for (let id = 1; id <= 257; id += 2) server.session.receive(record(open(id)))
  await finishMicrotasks()
  expect(server.frames()).toMatchObject([{ type: FrameType.RST, streamId: 257, payload: uint32(ErrorCode.TOO_MANY_STREAMS) }])
  expect(incoming).toHaveLength(128)
  server.session.receive(record(control(FrameType.RST, 1, uint32(ErrorCode.CANCEL))))
  server.session.receive(record(open(259)))
  expect(incoming.at(-1)?.id).toBe(259)
  expect(server.close).not.toHaveBeenCalled()
})

it.each([FrameType.FIN, FrameType.DATA])('rejects frame %i after the active peer direction sent FIN', async type => {
  const peer = endpoint({ profile: 'plaintext', initiator: false, onStream: stream => stream.accept() })
  peer.session.receive(record(open(1)))
  peer.session.receive(record(control(FrameType.FIN, 1)))
  peer.session.receive(record(type === FrameType.DATA ? { ...open(1), type, payload: bytes(1) } : control(type, 1)))
  expect(await peer.session.closed).toMatchObject({ code: ErrorCode.PROTOCOL_ERROR })
})

it('rejects an OPEN_ACK for a peer-originated stream or a second OPEN_ACK for a local stream', async () => {
  const peer = endpoint({ profile: 'plaintext', initiator: false, onStream: stream => stream.accept() })
  peer.session.receive(record(open(1)))
  peer.session.receive(record(control(FrameType.OPEN_ACK, 1)))
  expect(await peer.session.closed).toMatchObject({ code: ErrorCode.PROTOCOL_ERROR })

  const opener = endpoint({ profile: 'plaintext', initiator: true })
  const local = opener.session.openStream('events')
  await local.write(bytes(1))
  const ack = record(control(FrameType.OPEN_ACK, 1))
  opener.session.receive(ack)
  await local.accepted
  opener.session.receive(ack)
  expect(await opener.session.closed).toMatchObject({ code: ErrorCode.PROTOCOL_ERROR })
})

it('ignores control frames for closed streams and still returns connection credit for discarded DATA', async () => {
  const peer = endpoint({ profile: 'plaintext', initiator: false, onStream: stream => stream.reset() })
  peer.session.receive(record(open(1)))
  peer.session.receive(record(open(3)))
  peer.session.receive(record(control(FrameType.OPEN_ACK, 1)))
  peer.session.receive(record(control(FrameType.FIN, 3)))
  peer.session.receive(record({ ...open(1), type: FrameType.DATA, payload: bytes(1) }))
  await finishMicrotasks()
  expect(peer.frames().slice(2)).toMatchObject([{ type: FrameType.WINDOW_UPDATE, streamId: 0, payload: uint32(1) }])
  expect(peer.close).not.toHaveBeenCalled()
})

it('replenishes the active stream only when read, and lets a fast stream bypass the slow one', async () => {
  const incoming: MuxIncomingStream[] = []
  const { client, server } = pair(stream => { stream.accept(); incoming.push(stream) })
  const slow = client.session.openStream('slow', empty, 0)
  const fast = client.session.openStream('fast', empty, 2)
  let completed = false
  const slowWrite = slow.write(new Uint8Array(262_145)).then(() => { completed = true })
  await fast.write(bytes(4))
  const beforeFast = client.frames().filter(f => f.type === FrameType.DATA).findIndex(f => f.streamId === fast.id)
  expect(beforeFast).toBe(8)
  await finishMicrotasks()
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

it.each([[0, 1_048_576], [1, 262_144]])('caps current available window for target %i', async (streamId, initial) => {
  let stream!: MuxIncomingStream
  const receiver = endpoint({ profile: 'plaintext', initiator: false, onStream: incoming => {
    stream = incoming
    incoming.accept()
  } })
  receiver.session.receive(record(open(1)))
  const update = (amount: number) => receiver.session.receive(record(control(FrameType.WINDOW_UPDATE, streamId, uint32(amount))))
  await stream.write(bytes(8))
  update(maxWindow - initial + 1)
  expect(receiver.close).not.toHaveBeenCalled()
  update(1)
  expect(await receiver.session.closed).toMatchObject({ code: ErrorCode.FLOW_CONTROL_ERROR })
  expect(codeAt(receiver.frames().at(-1)!.payload, 4)).toBe(ErrorCode.FLOW_CONTROL_ERROR)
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

it('rotates saturated tiers by bytes, splitting a DATA frame at the quantum boundary', async () => {
  const sender = endpoint({ profile: 'plaintext', initiator: true })
  const [high, normal, bulk] = [0, 1, 2].map(priority => sender.session.openStream('events', empty, priority))
  const n = MAX_DATA_PAYLOAD_SIZE
  await Promise.all([
    high.write(bytes(7)), high.write(new Uint8Array(9 * n)),
    normal.write(new Uint8Array(5 * n)), bulk.write(new Uint8Array(2 * n)),
  ])
  expect(sender.frames().filter(f => f.type === FrameType.DATA).map(f => [f.streamId, f.payload.length])).toEqual([
    [high.id, 1], ...Array.from({ length: 7 }, () => [high.id, n]), [high.id, n - 1],
    ...Array.from({ length: 4 }, () => [normal.id, n]), [bulk.id, n],
    [high.id, n], [high.id, 1], [normal.id, n], [bulk.id, n],
  ])
})

it('shares batch credit across streams and waits for flagged credit even after RST', async () => {
  const sender = endpoint({ profile: 'plaintext', initiator: true })
  const first = sender.session.openStream('bulk', empty, 2)
  const second = sender.session.openStream('bulk', empty, 2)
  const n = MAX_DATA_PAYLOAD_SIZE
  const firstWrite = first.write(new Uint8Array(8 * n))
  const secondWrite = second.write(new Uint8Array(8 * n + 1))
  await firstWrite
  await finishMicrotasks()
  const data = () => sender.frames().filter(f => f.type === FrameType.DATA)
  expect(data().map(f => f.streamId)).toEqual(Array.from({ length: 8 }, () => [first.id, second.id]).flat())
  sender.session.receive(record(control(FrameType.RST, first.id, uint32(ErrorCode.CANCEL))))
  sender.session.receive(record(control(FrameType.WINDOW_UPDATE, 0, uint32(1))))
  sender.session.receive(record(control(FrameType.WINDOW_UPDATE, second.id, uint32(1))))
  await finishMicrotasks()
  expect(data()).toHaveLength(16)
  sender.session.receive(record({ ...control(FrameType.WINDOW_UPDATE, 0, uint32(1)), flags: 1 }))
  await secondWrite
  expect(data().at(-1)).toMatchObject({ streamId: second.id, payload: bytes(0) })
  sender.session.receive(record({ ...control(FrameType.WINDOW_UPDATE, 0, uint32(16 * n + 1)), flags: 1 }))
  expect(await sender.session.closed).toMatchObject({ code: ErrorCode.FLOW_CONTROL_ERROR })
})

it('returns distinct encrypted credit for buffered and discarded DATA and stream credit only after read', async () => {
  let bulk!: MuxIncomingStream
  const receiver = endpoint({ ...noiseServer, authenticate: () => bytes(18), onStream(stream) {
    if (stream.id === 3) stream.reset()
    else {
      if (stream.priority === 2) bulk = stream
      stream.accept()
    }
  } })
  const initiator = new NoiseHandshake(noiseClient)
  receiver.session.receive(encodeRecord(initiator.writeMessage()))
  await finishMicrotasks()
  initiator.readMessage(receiver.sent[0].subarray(2))
  const noise = initiator.split()
  const send = (f: Frame) => receiver.session.receive(encodeRecord(noise.encrypt(encodeFrame(f))))
  const updates = () => receiver.sent.splice(1).map(r => decodeFrame(noise.decrypt(r.subarray(2))))
    .filter(f => f.type === FrameType.WINDOW_UPDATE)
  send(control(FrameType.AUTH, 0, bytes(17)))
  await receiver.session.ready
  const batch = { ...open(1), priority: 2 }
  send(batch)
  send({ ...batch, streamId: 3 })
  send(open(5))
  const data = { ...batch, type: FrameType.DATA, payload: bytes(1, 2) }
  send(data)
  send({ ...data, streamId: 3, payload: bytes(3) })
  send({ ...data, streamId: 5, priority: 1 })
  await bulk.accepted
  await finishMicrotasks()
  expect(updates()).toEqual([
    { ...control(FrameType.WINDOW_UPDATE, 0, uint32(3)), flags: 1 },
    control(FrameType.WINDOW_UPDATE, 0, uint32(2)),
  ])
  expect(await bulk[Symbol.asyncIterator]().next()).toMatchObject({ value: bytes(1, 2) })
  await finishMicrotasks()
  expect(updates()).toEqual([control(FrameType.WINDOW_UPDATE, 1, uint32(2))])
})

it('rejects a peer exceeding batch receive credit even on a retired stream', async () => {
  const receiver = endpoint({ profile: 'plaintext', initiator: false })
  const batch = { ...open(1), priority: 2 }
  receiver.session.receive(record(batch))
  const data = record({ ...batch, type: FrameType.DATA, payload: new Uint8Array(MAX_DATA_PAYLOAD_SIZE) })
  for (let i = 0; i < 16; i++) receiver.session.receive(data)
  expect(receiver.close).not.toHaveBeenCalled()
  receiver.session.receive(data)
  expect(await receiver.session.closed).toMatchObject({ code: ErrorCode.FLOW_CONTROL_ERROR })
})

it('closes instead of growing the control queue while the carrier is stalled', async () => {
  const sender = endpoint({ profile: 'plaintext', initiator: true })
  const ping = record(control(FrameType.PING, 0, new Uint8Array(8)))
  for (let i = 0; i < 1025; i++) sender.session.receive(ping)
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
  expect(peer.frames().every(f => f.type === FrameType.PING)).toBe(true)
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
  expect(server.frames().find(f => f.type === FrameType.RST && f.streamId === 3)?.payload)
    .toEqual(uint32(ErrorCode.REFUSED_STREAM))
  expect(() => client.session.openStream('new')).toThrow()
  expect(() => server.session.openStream('new')).toThrow()
  await accepted.write(bytes(3))
  clock.advance(29_999)
  expect(server.close).not.toHaveBeenCalled()
  clock.advance(1)
  expect(await server.session.closed).toMatchObject({ code: ErrorCode.NO_ERROR })
  expect(server.close).toHaveBeenCalledOnce()
  expect(server.end).not.toHaveBeenCalled()
})

it('ends the output of a drained carrier and closes it 30 seconds later', async () => {
  const clock = new Clock()
  const { client } = pair(stream => { stream.accept(); void stream.closeWrite() }, { clock })
  const stream = client.session.openStream('last')
  await stream.accepted
  client.session.goAway()
  await finishMicrotasks()
  expect(client.end).not.toHaveBeenCalled()
  await stream.closeWrite()
  expect(await client.session.closed).toMatchObject({ code: ErrorCode.NO_ERROR })
  expect(client.end).toHaveBeenCalledOnce()
  clock.advance(29_999)
  expect(client.close).not.toHaveBeenCalled()
  clock.advance(1)
  expect(client.close).toHaveBeenCalledOnce()
})

it.each([
  ['a local GOAWAY', ({ client }: ReturnType<typeof pair>) => client.session.goAway()],
  ['a peer GOAWAY', ({ server }: ReturnType<typeof pair>) => server.session.goAway()],
  ['closure', ({ client }: ReturnType<typeof pair>) => client.session.close()],
])('is draining after %s', async (_, stop) => {
  const sessions = pair(stream => stream.accept())
  const stream = sessions.client.session.openStream('running')
  await stream.accepted
  const draining = vi.fn()
  void sessions.client.session.draining.then(draining)
  await finishMicrotasks()
  expect(draining).not.toHaveBeenCalled()
  stop(sessions)
  await finishMicrotasks()
  expect(draining).toHaveBeenCalledOnce()
  expect(() => sessions.client.session.openStream('new')).toThrow(MuxError)
})

it('is draining from a protocol error on, although a stalled send delays closure', async () => {
  const peer = endpoint({ profile: 'plaintext', initiator: true }, () => new Promise(() => {}))
  peer.session.openStream('stalled')
  await finishMicrotasks()
  const draining = vi.fn()
  const closed = vi.fn()
  void peer.session.draining.then(draining)
  void peer.session.closed.then(closed)
  peer.session.receive(record(control(FrameType.FIN, 3)))
  await finishMicrotasks()
  expect(draining).toHaveBeenCalledOnce()
  expect(closed).not.toHaveBeenCalled()
})

it('counts only submitted OPEN_ACKs in GOAWAY and refuses later OPENs', async () => {
  let release!: () => void
  const blocked = new Promise<void>(resolve => { release = resolve })
  const onStream = vi.fn((stream: MuxIncomingStream) => stream.accept())
  const server = endpoint({ profile: 'plaintext', initiator: false, onStream }, () => blocked)
  server.session.receive(record(open(1)))
  await finishMicrotasks()
  expect(server.frames()).toMatchObject([{ type: FrameType.OPEN_ACK, streamId: 1 }])
  server.session.receive(record(open(3)))
  const unacknowledged = onStream.mock.calls[1][0]
  server.session.goAway()
  await expect(unacknowledged.accepted).rejects.toMatchObject({ code: ErrorCode.REFUSED_STREAM })
  release()
  await finishMicrotasks()
  server.session.receive(record(open(5)))
  await finishMicrotasks()
  expect(onStream).toHaveBeenCalledTimes(2)
  expect(server.frames().slice(1)).toMatchObject([
    { type: FrameType.GOAWAY, payload: bytes(...uint32(1), ...uint32(ErrorCode.NO_ERROR)) },
    { type: FrameType.RST, streamId: 3, payload: uint32(ErrorCode.REFUSED_STREAM) },
    { type: FrameType.RST, streamId: 5, payload: uint32(ErrorCode.REFUSED_STREAM) },
  ])
})

it('reports unknown RST and GOAWAY codes unchanged with their UTF-8 reason', async () => {
  const peer = endpoint({ profile: 'plaintext', initiator: true })
  const stream = peer.session.openStream('events')
  await stream.write(bytes(1))
  const code = 0xfedc_ba98
  const reason = '\uFEFF结束'
  const payload = bytes(...uint32(code), ...new TextEncoder().encode(reason))
  peer.session.receive(record(control(FrameType.RST, 1, payload)))
  await expect(stream.accepted).rejects.toMatchObject({ code, message: reason })
  peer.session.receive(record(control(FrameType.GOAWAY, 0, bytes(...uint32(0), ...payload))))
  peer.session.close()
  expect(await peer.session.closed).toMatchObject({ code, message: reason })
})

it('resets its 15-second PING deadline on inbound and outbound activity', async () => {
  const clock = new Clock()
  const peer = endpoint({ profile: 'plaintext', initiator: true, clock })
  clock.advance(10_000)
  peer.session.receive(record({ ...control(FrameType.PING, 0, new Uint8Array(8)), flags: 1 }))
  clock.advance(14_999)
  await finishMicrotasks()
  expect(peer.sent).toHaveLength(0)
  await peer.session.openStream('events').write(bytes(1))
  clock.advance(14_999)
  await finishMicrotasks()
  expect(peer.frames().map(f => f.type)).toEqual([FrameType.OPEN, FrameType.DATA])
  clock.advance(1)
  await finishMicrotasks()
  expect(peer.frames().at(-1)).toMatchObject({ type: FrameType.PING, flags: 0 })
})

const initiatorKey = new Uint8Array(32).fill(1)
const responderKey = new Uint8Array(32).fill(2)
const noiseClient = {
  profile: 'noise', initiator: true, staticPrivateKey: initiatorKey,
  remoteStaticPublicKey: x25519.getPublicKey(responderKey), auth: bytes(17),
} as const
const noiseServer = { profile: 'noise', initiator: false, staticPrivateKey: responderKey } as const

function expectCleared(keys: Uint8Array[]) {
  for (const key of keys) expect(key.every(byte => byte === 0)).toBe(true)
}

function transportKeys(session: MuxSession) {
  const noise = session['noise']!
  return [noise['sendKey'], noise['receiveKey']]
}

it('wipes handshake keys if the initiator cannot write its first Noise message', () => {
  const clear = vi.spyOn(NoiseHandshake.prototype, 'clear')
  try {
    // A low-order pinned public key makes X25519 fail after the handshake takes ownership.
    expect(() => endpoint({ ...noiseClient, remoteStaticPublicKey: new Uint8Array(32) })).toThrow()
    expect(clear).toHaveBeenCalledOnce()
    const handshake = clear.mock.contexts[0] as NoiseHandshake
    expectCleared([handshake['staticPrivateKey'], handshake['ephemeralPrivateKey'], handshake['chainingKey']])
  } finally {
    clear.mockRestore()
  }
})

it('wipes transport keys after the final encrypted GOAWAY on a normal drain', async () => {
  const client = endpoint(noiseClient, value => server.session.receive(value))
  const server = endpoint({ ...noiseServer, authenticate: () => bytes(18) }, value => client.session.receive(value))
  await client.session.ready
  const keys = transportKeys(server.session)
  expect(keys.every(key => key.some(byte => byte !== 0))).toBe(true)
  server.session.goAway()
  expect(await server.session.closed).toMatchObject({ code: ErrorCode.NO_ERROR })
  expectCleared(keys)
  client.session.close()
  expect(await client.session.closed).toMatchObject({ code: ErrorCode.NO_ERROR })
})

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
  // An invalid tag closes the carrier and wipes the transport keys without a protocol response.
  const keys = transportKeys(server.session)
  server.sent.length = 0
  server.session.receive(damaged)
  expect(await server.session.closed).toMatchObject({ code: ErrorCode.PROTOCOL_ERROR })
  expect(server.sent).toHaveLength(0)
  expectCleared(keys)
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
  const authKeys = [...transportKeys(stalled.session), ...transportKeys(stalledClient.session)]
  const handshake = silent.session['handshake']!
  const handshakeKeys = [handshake['staticPrivateKey'], handshake['ephemeralPrivateKey'],
    handshake['chainingKey'], handshake['cipherKey']!]
  const counts = [stalled.sent.length, stalledClient.sent.length, silent.sent.length]
  clock.advance(9_999)
  expect(stalled.close).not.toHaveBeenCalled()
  expect(silent.close).not.toHaveBeenCalled()
  clock.advance(1)
  await expect(stalled.session.ready).rejects.toMatchObject({ code: ErrorCode.TIMEOUT })
  await expect(stalledClient.session.ready).rejects.toMatchObject({ code: ErrorCode.TIMEOUT })
  await expect(silent.session.ready).rejects.toMatchObject({ code: ErrorCode.TIMEOUT })
  expect([stalled.sent.length, stalledClient.sent.length, silent.sent.length]).toEqual(counts)
  expectCleared([...authKeys, ...handshakeKeys])
  expect(initiatorKey).toEqual(new Uint8Array(32).fill(1))
})
