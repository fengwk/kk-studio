import {
  decodeFrame, encodeFrame, encodeRecord, ErrorCode, FrameType,
  FRAME_HEADER_SIZE, MAX_DATA_PAYLOAD_SIZE, MAX_RECORD_BODY_SIZE, RecordDecoder,
} from './frame'
import type { Frame } from './frame'
import { NoiseHandshake } from './noise'
import type { NoiseOptions, NoiseTransport } from './noise'

const STREAM_WINDOW = 262_144
const CONNECTION_WINDOW = 1_048_576
const MAX_WINDOW = 0x7fff_ffff
const NOISE_TAG_SIZE = 16
const MAX_STREAM_ID = 0xffff_ffff
const MAX_PEER_STREAMS = 128
const MAX_CONTROL = 1024
const NEGOTIATION_TIMEOUT = 10_000
const PING_INTERVAL = 15_000
const RECEIVE_TIMEOUT = 45_000
const DRAIN_TIMEOUT = 30_000
const EMPTY = new Uint8Array()
const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { ignoreBOM: true })

export interface MuxTransport {
  /** Send one record. Do not resolve until another record can be submitted. */
  send(record: Uint8Array): void | Promise<void>
  close(): void
}

export interface MuxClock {
  now(): number
  schedule(delayMs: number, callback: () => void): () => void
}

const systemClock: MuxClock = {
  now: () => performance.now(),
  schedule(delay, callback) {
    const timer = setTimeout(callback, delay)
    return () => clearTimeout(timer)
  },
}

type Authenticate = (payload: Uint8Array, peerStaticPublicKey: Uint8Array) =>
  Uint8Array | null | Promise<Uint8Array | null>

type Profile =
  | { profile: 'plaintext'; initiator: boolean }
  | ({ profile: 'noise'; auth: Uint8Array } & Extract<NoiseOptions, { initiator: true }>)
  | ({
      profile: 'noise'
      authenticate: Authenticate
    } & Extract<NoiseOptions, { initiator: false }>)

export type MuxSessionOptions = Profile & {
  clock?: MuxClock
  /** Accept or reset the stream. With no handler, all incoming streams are rejected. */
  onStream?: (stream: MuxIncomingStream) => void | Promise<void>
}

export interface MuxStream extends AsyncIterable<Uint8Array> {
  readonly id: number
  readonly type: string
  readonly priority: number
  /** Resolves to the OPEN_ACK payload. Writes may start before it resolves. */
  readonly accepted: Promise<Uint8Array>
  /** Await each write to apply carrier and flow-control backpressure. */
  write(bytes: Uint8Array): Promise<void>
  /** Sends FIN after all previously submitted writes. */
  closeWrite(): Promise<void>
  reset(code?: ErrorCode, reason?: string): void
}

export interface MuxIncomingStream extends MuxStream {
  readonly params: Uint8Array
  accept(params?: Uint8Array): void
}

export class MuxError extends Error {
  constructor(readonly code: ErrorCode, message: string) {
    super(message)
    this.name = 'MuxError'
  }
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: MuxError) => void
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

function observe<T>(promise: Promise<T>): Promise<T> {
  // Callers need not wait on optional events such as OPEN_ACK.
  void promise.catch(() => {})
  return promise
}

function fields(values: number[], suffix = EMPTY): Uint8Array {
  const bytes = new Uint8Array(values.length * 4 + suffix.length)
  const view = new DataView(bytes.buffer)
  values.forEach((value, index) => view.setUint32(index * 4, value))
  bytes.set(suffix, values.length * 4)
  return bytes
}

function uint32(bytes: Uint8Array, offset = 0): number {
  return new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength).getUint32(offset)
}

function frame(type: FrameType, streamId = 0, payload = EMPTY, priority = 0, flags = 0): Frame {
  return { type, streamId, payload, priority, flags }
}

type Write = ReturnType<typeof deferred<void>> & { bytes: Uint8Array; offset: number }

type StreamActions = {
  accept: (stream: Stream, params: Uint8Array) => void
  reset: (stream: Stream, code: ErrorCode, reason: string) => void
  consumed: (stream: Stream, size: number) => void
  wake: () => void
}

class Stream implements MuxIncomingStream {
  readonly acknowledgement = deferred<Uint8Array>()
  readonly accepted = observe(this.acknowledgement.promise)
  readonly writes: Write[] = []
  finishing?: ReturnType<typeof deferred<void>>
  sendWindow = STREAM_WINDOW
  receiveWindow = STREAM_WINDOW
  acknowledged = false
  sentFin = false
  receivedFin = false
  private failure?: MuxError
  private buffer: Uint8Array[] = []
  private bufferHead = 0
  private readers: ReturnType<typeof deferred<Uint8Array | undefined>>[] = []

  constructor(
    readonly id: number,
    readonly type: string,
    readonly params: Uint8Array,
    readonly priority: number,
    readonly local: boolean,
    private readonly actions: StreamActions,
  ) {}

  accept(params = EMPTY): void {
    this.actions.accept(this, params)
  }

  write(bytes: Uint8Array): Promise<void> {
    if (this.failure || this.finishing) {
      return Promise.reject(this.failure ?? new MuxError(ErrorCode.STREAM_CLOSED, 'Write side is closed'))
    }
    if (!bytes.length) return Promise.resolve()
    const write = { ...deferred<void>(), bytes: bytes.slice(), offset: 0 }
    this.writes.push(write)
    this.actions.wake()
    return write.promise
  }

  closeWrite(): Promise<void> {
    if (this.failure) return Promise.reject(this.failure)
    this.finishing ??= deferred<void>()
    this.actions.wake()
    return this.finishing.promise
  }

  reset(code = ErrorCode.CANCEL, reason = ''): void {
    this.actions.reset(this, code, reason)
  }

  async *[Symbol.asyncIterator](): AsyncGenerator<Uint8Array> {
    for (;;) {
      const read = deferred<Uint8Array | undefined>()
      this.readers.push(read)
      this.deliver()
      const bytes = await read.promise
      if (bytes === undefined) return
      yield bytes
    }
  }

  acknowledge(params: Uint8Array): void {
    this.acknowledged = true
    this.acknowledgement.resolve(params)
    this.deliver()
  }

  receive(bytes: Uint8Array): void {
    this.buffer.push(bytes)
    this.deliver()
  }

  receiveFin(): void {
    this.receivedFin = true
    this.deliver()
  }

  fail(error: MuxError): void {
    this.failure = error
    this.acknowledgement.reject(error)
    this.finishing?.reject(error)
    for (const write of this.writes) write.reject(error)
    this.writes.length = 0
    this.buffer = []
    this.bufferHead = 0
    this.deliver()
  }

  private deliver(): void {
    while (this.readers.length) {
      if (this.failure) {
        this.readers.shift()!.reject(this.failure)
      } else if (!this.local && !this.acknowledged) {
        return
      } else if (this.bufferHead < this.buffer.length) {
        const bytes = this.buffer[this.bufferHead++]
        if (this.bufferHead === this.buffer.length) {
          this.buffer = []
          this.bufferHead = 0
        } else if (this.bufferHead * 2 >= this.buffer.length) {
          this.buffer = this.buffer.slice(this.bufferHead)
          this.bufferHead = 0
        }
        this.readers.shift()!.resolve(bytes)
        this.actions.consumed(this, bytes.length)
      } else if (this.receivedFin) {
        this.readers.shift()!.resolve(undefined)
      } else {
        return
      }
    }
  }
}

type Outbound = { bytes: Uint8Array; beforeSend?: () => void } | { frame: Frame; beforeSend?: () => void }
type Phase = 'handshake' | 'auth' | 'ready' | 'closing' | 'closed'

export class MuxSession {
  private readonly readyState = deferred<Uint8Array>()
  /** Resolves after authentication, with the peer's AUTH_ACK payload for an initiator. */
  readonly ready = observe(this.readyState.promise)
  private readonly closedState = deferred<MuxError>()
  readonly closed = this.closedState.promise
  private readonly records = new RecordDecoder()
  private readonly clock: MuxClock
  private readonly initiator: boolean
  private readonly onStream: MuxSessionOptions['onStream']
  private readonly authenticate?: Authenticate
  private authPayload?: Uint8Array
  private peerKey?: Uint8Array
  private readonly control: Outbound[] = []
  private readonly credits = new Map<number, Frame>()
  private readonly streams = new Map<number, Stream>()
  private readonly peerIdRanges: Array<{ first: number; last: number }> = []
  private readonly lastScheduled = [0, 0, 0]
  private phase: Phase
  private handshake?: NoiseHandshake
  private noise?: NoiseTransport
  private gotAuth = false
  private sentAuth = false
  private phaseDeadline = Infinity
  private drainDeadline = Infinity
  private lastReceived: number
  private lastSent: number
  private stopTimer?: () => void
  private lastPeerId = 0
  private lastAccepted = 0
  private peerStreams = 0
  private nextId: number
  private lastLocalId = 0
  private sendWindow = CONNECTION_WINDOW
  private receiveWindow = CONNECTION_WINDOW
  private peerGoAway?: number
  private localGoAway?: MuxError
  private terminal?: MuxError
  private pumping = false
  private sending = false

  constructor(private readonly transport: MuxTransport, options: MuxSessionOptions) {
    this.initiator = options.initiator
    this.onStream = options.onStream
    this.clock = options.clock ?? systemClock
    this.lastReceived = this.lastSent = this.clock.now()
    this.nextId = options.initiator ? 1 : 2
    if (options.profile === 'noise') {
      this.phase = 'handshake'
      this.phaseDeadline = this.clock.now() + NEGOTIATION_TIMEOUT
      this.handshake = new NoiseHandshake(options)
      if (options.initiator) {
        // Snapshot the opaque auth payload before the asynchronous handshake.
        this.validateOutgoing(frame(FrameType.AUTH, 0, options.auth))
        this.authPayload = options.auth.slice()
        this.enqueue({ bytes: encodeRecord(this.handshake.writeMessage()) })
      } else {
        this.authenticate = options.authenticate
      }
    } else {
      this.phase = 'ready'
      this.readyState.resolve(EMPTY)
    }
    this.armTimer()
  }

  openStream(type: string, params = EMPTY, priority = 1): MuxStream {
    if (this.phase !== 'ready' || this.localGoAway || this.peerGoAway !== undefined) {
      throw new MuxError(ErrorCode.REFUSED_STREAM, 'Session is not accepting new streams')
    }
    if (this.nextId > MAX_STREAM_ID) {
      this.goAway(ErrorCode.NO_ERROR, 'Stream IDs exhausted')
      throw new MuxError(ErrorCode.REFUSED_STREAM, 'Stream IDs exhausted')
    }
    if (!/^[\x20-\x7e]{1,255}$/.test(type)) throw new TypeError('Invalid stream type')
    const payload = new Uint8Array(1 + type.length + params.length)
    payload[0] = type.length
    payload.set(encoder.encode(type), 1)
    payload.set(params, 1 + type.length)
    const open = frame(FrameType.OPEN, this.nextId, payload, priority)
    this.validateOutgoing(open)
    const stream = this.makeStream(open.streamId, type, params, priority, true)
    this.nextId += 2
    this.enqueue({ frame: open, beforeSend: () => { this.lastLocalId = open.streamId } })
    return stream
  }

  /** Feed bytes in carrier order, irrespective of carrier message boundaries. */
  receive(chunk: Uint8Array): void {
    if (this.phase === 'closed' || this.phase === 'closing') return
    if (this.negotiationExpired()) return
    try {
      for (const record of this.records.push(chunk)) {
        if (this.phase === 'handshake') {
          this.receiveHandshake(record)
        } else {
          let plaintext: Uint8Array
          try {
            plaintext = this.noise ? this.noise.decrypt(record) : record
          } catch {
            this.finish(new MuxError(ErrorCode.PROTOCOL_ERROR, 'Noise decryption failed'))
            return
          }
          const message = decodeFrame(plaintext)
          this.lastReceived = this.clock.now()
          this.receiveFrame(message)
        }
        if (this.terminal) return
      }
    } catch (error) {
      this.abort(error instanceof MuxError ? error : new MuxError(ErrorCode.PROTOCOL_ERROR, 'Invalid Mux record or frame'))
    }
  }

  /** Report a disconnection or close the transport immediately. */
  close(): void {
    this.finish(this.terminal ?? this.localGoAway ?? new MuxError(ErrorCode.STREAM_CLOSED, 'Transport closed'))
  }

  goAway(code = ErrorCode.NO_ERROR, reason = ''): void {
    if (this.phase === 'closed' || this.phase === 'closing' || this.localGoAway) return
    const message = this.goAwayFrame(code, reason)
    this.validateOutgoing(message)
    const error = new MuxError(code, reason)
    if (this.phase !== 'ready') {
      this.abort(error)
      return
    }
    this.localGoAway = error
    this.drainDeadline = this.clock.now() + DRAIN_TIMEOUT
    this.enqueue({ frame: message })
    for (const stream of this.streams.values()) {
      if (!stream.local && !stream.acknowledged) this.resetStream(stream, ErrorCode.REFUSED_STREAM, '')
    }
    this.armTimer()
  }

  private receiveHandshake(record: Uint8Array): void {
    const handshake = this.handshake!
    if (record.length !== (this.initiator ? 48 : 96)) {
      throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Invalid Mux Noise handshake length')
    }
    handshake.readMessage(record)
    if (!this.initiator) this.enqueue({ bytes: encodeRecord(handshake.writeMessage()) })
    this.noise = handshake.split()
    this.peerKey = handshake.remoteStaticPublicKey
    this.handshake = undefined
    this.phase = 'auth'
    this.phaseDeadline = this.clock.now() + NEGOTIATION_TIMEOUT
    if (this.authPayload) {
      const auth = frame(FrameType.AUTH, 0, this.authPayload)
      this.authPayload = undefined
      this.enqueue({ frame: auth, beforeSend: () => { this.sentAuth = true } })
    }
    this.armTimer()
  }

  private receiveAuth(message: Frame): void {
    const authenticate = this.authenticate
    if (this.initiator && this.sentAuth && message.type === FrameType.AUTH_ACK) {
      this.markReady(message.payload)
    } else if (authenticate && !this.gotAuth && message.type === FrameType.AUTH) {
      this.gotAuth = true
      const peerKey = this.peerKey!
      void Promise.resolve().then(() => {
        if (this.phase === 'auth') return authenticate(message.payload, peerKey)
      }).then(ack => {
        if (this.phase !== 'auth' || this.negotiationExpired()) return
        if (ack == null) {
          this.abort(new MuxError(ErrorCode.UNAUTHORIZED, 'Authentication rejected'))
          return
        }
        const reply = frame(FrameType.AUTH_ACK, 0, ack.slice())
        this.validateOutgoing(reply)
        this.enqueue({ frame: reply, beforeSend: () => this.markReady(EMPTY) })
      }).catch(() => {
        if (this.phase === 'auth') this.abort(new MuxError(ErrorCode.UNAUTHORIZED, 'Authentication failed'))
      })
    } else {
      throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Unexpected frame before authentication')
    }
  }

  private markReady(ack: Uint8Array): void {
    this.peerKey = undefined
    this.phase = 'ready'
    this.lastReceived = this.lastSent = this.clock.now()
    this.readyState.resolve(ack)
    this.armTimer()
  }

  private receiveFrame(message: Frame): void {
    const { type, streamId, payload } = message
    if (type === FrameType.GOAWAY) {
      this.receiveGoAway(payload)
      return
    }
    if (this.phase === 'auth') {
      this.receiveAuth(message)
      return
    }
    if (type === FrameType.AUTH || type === FrameType.AUTH_ACK) {
      throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Unexpected AUTH')
    }
    if (type === FrameType.PING) {
      if (!message.flags) this.enqueue({ frame: frame(FrameType.PING, 0, payload, 0, 1) })
      return
    }
    if (type === FrameType.OPEN) {
      this.receiveOpen(message)
      return
    }
    if (streamId === 0) {
      this.sendWindow = this.increaseWindow(this.sendWindow, uint32(payload))
      this.wake()
      return
    }
    const stream = this.streams.get(streamId)
    if (!this.wasOpened(streamId)) {
      throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Frame for an unopened stream')
    }
    if (type === FrameType.DATA) {
      this.receiveData(message, stream)
    } else if (stream) {
      switch (type) {
        case FrameType.OPEN_ACK:
          if (!stream.local || stream.acknowledged) {
            throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Unexpected OPEN_ACK')
          }
          stream.acknowledge(payload)
          break
        case FrameType.FIN:
          if (stream.receivedFin || (stream.local && !stream.acknowledged)) {
            throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Unexpected FIN')
          }
          stream.receiveFin()
          this.releaseIfFinished(stream)
          break
        case FrameType.RST:
          this.drop(stream, new MuxError(uint32(payload), decoder.decode(payload.subarray(4))))
          break
        case FrameType.WINDOW_UPDATE:
          stream.sendWindow = this.increaseWindow(stream.sendWindow, uint32(payload))
          this.wake()
          break
      }
    }
  }

  private receiveGoAway(payload: Uint8Array): void {
    const lastId = uint32(payload)
    if ((lastId !== 0 && (!this.isLocal(lastId) || lastId > this.lastLocalId)) ||
        (this.peerGoAway !== undefined && lastId > this.peerGoAway)) {
      throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Invalid GOAWAY stream ID')
    }
    if (this.phase === 'auth') {
      this.finish(new MuxError(uint32(payload, 4), decoder.decode(payload.subarray(8))))
      return
    }
    this.peerGoAway = lastId
    for (const stream of this.streams.values()) {
      if (stream.local && stream.id > lastId) {
        this.drop(stream, new MuxError(ErrorCode.REFUSED_STREAM, 'Stream was not processed before GOAWAY'))
      }
    }
    // Do not send queued OPENs outside the peer's cutoff.
    for (let i = this.control.length - 1; i >= 0; i--) {
      const entry = this.control[i]
      if ('frame' in entry && this.isLocal(entry.frame.streamId) && entry.frame.streamId > lastId) {
        this.control.splice(i, 1)
        this.credits.delete(entry.frame.streamId)
      }
    }
  }

  private isLocal(id: number): boolean {
    return id % 2 === (this.initiator ? 1 : 0)
  }

  private wasOpened(id: number): boolean {
    if (this.isLocal(id)) return id <= this.lastLocalId
    // A peer may skip IDs. Keep ranges so the common sequential case uses constant space.
    let left = 0
    let right = this.peerIdRanges.length
    while (left < right) {
      const middle = Math.floor((left + right) / 2)
      const range = this.peerIdRanges[middle]
      if (id < range.first) right = middle
      else if (id > range.last) left = middle + 1
      else return true
    }
    return false
  }

  private receiveOpen(message: Frame): void {
    const { streamId, payload, priority } = message
    if (this.isLocal(streamId) || streamId <= this.lastPeerId) {
      throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Invalid peer stream ID')
    }
    this.lastPeerId = streamId
    const range = this.peerIdRanges.at(-1)
    if (range && streamId === range.last + 2) range.last = streamId
    else this.peerIdRanges.push({ first: streamId, last: streamId })
    const listener = this.onStream
    if (this.localGoAway || this.peerStreams >= MAX_PEER_STREAMS || !listener) {
      const code = this.localGoAway ? ErrorCode.REFUSED_STREAM : this.peerStreams >= MAX_PEER_STREAMS
        ? ErrorCode.TOO_MANY_STREAMS : ErrorCode.UNSUPPORTED_STREAM_TYPE
      this.enqueue({ frame: frame(FrameType.RST, streamId, fields([code])) })
      return
    }
    const nameEnd = payload[0] + 1
    const stream = this.makeStream(streamId, decoder.decode(payload.subarray(1, nameEnd)),
      payload.slice(nameEnd), priority, false)
    try {
      void Promise.resolve(listener(stream)).catch(() => stream.reset(ErrorCode.INTERNAL_ERROR))
    } catch {
      stream.reset(ErrorCode.INTERNAL_ERROR)
    }
  }

  private receiveData({ payload, priority }: Frame, stream?: Stream): void {
    this.receiveWindow -= payload.length
    if (this.receiveWindow < 0) throw new MuxError(ErrorCode.FLOW_CONTROL_ERROR, 'Connection window exceeded')
    if (stream) {
      if (stream.priority !== priority || stream.receivedFin || (stream.local && !stream.acknowledged)) {
        throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Unexpected DATA')
      }
      stream.receiveWindow -= payload.length
      if (stream.receiveWindow < 0) throw new MuxError(ErrorCode.FLOW_CONTROL_ERROR, 'Stream window exceeded')
      stream.receive(payload)
    }
    this.credit(0, payload.length)
  }

  private makeStream(id: number, type: string, params: Uint8Array, priority: number, local: boolean): Stream {
    const stream = new Stream(id, type, params, priority, local, {
      accept: (stream, ack) => this.acceptStream(stream, ack),
      reset: (stream, code, reason) => this.resetStream(stream, code, reason),
      consumed: (stream, size) => { if (this.streams.has(stream.id)) this.credit(stream.id, size) },
      wake: () => this.wake(),
    })
    this.streams.set(id, stream)
    if (!local) this.peerStreams++
    return stream
  }

  private acceptStream(stream: Stream, params: Uint8Array): void {
    if (stream.local || stream.acknowledged || !this.streams.has(stream.id)) {
      throw new MuxError(ErrorCode.STREAM_CLOSED, 'Cannot accept stream')
    }
    const ack = frame(FrameType.OPEN_ACK, stream.id, params.slice())
    this.validateOutgoing(ack)
    this.lastAccepted = Math.max(this.lastAccepted, stream.id)
    this.enqueue({ frame: ack })
    if (this.streams.has(stream.id)) stream.acknowledge(ack.payload.slice())
  }

  private resetStream(stream: Stream, code: ErrorCode, reason: string): void {
    if (!this.streams.has(stream.id)) return
    const reset = frame(FrameType.RST, stream.id, fields([code], encoder.encode(reason)))
    this.validateOutgoing(reset)
    this.enqueue({ frame: reset })
    this.drop(stream, new MuxError(code, reason))
  }

  private drop(stream: Stream, error?: MuxError): void {
    if (!this.streams.delete(stream.id)) return
    if (!stream.local) this.peerStreams--
    if (error) stream.fail(error)
    this.wake()
  }

  private releaseIfFinished(stream: Stream): void {
    if (stream.sentFin && stream.receivedFin) this.drop(stream)
  }

  private increaseWindow(current: number, increment: number): number {
    if (current + increment > MAX_WINDOW) throw new MuxError(ErrorCode.FLOW_CONTROL_ERROR, 'Window overflow')
    return current + increment
  }

  private credit(id: number, increment: number): void {
    const pending = this.credits.get(id)
    if (pending) {
      new DataView(pending.payload.buffer).setUint32(0, uint32(pending.payload) + increment)
      return
    }
    const update = frame(FrameType.WINDOW_UPDATE, id, fields([increment]))
    this.credits.set(id, update)
    this.enqueue({ frame: update, beforeSend: () => {
      this.credits.delete(id)
      const stream = this.streams.get(id)
      if (stream) stream.receiveWindow += uint32(update.payload)
      else if (!id) this.receiveWindow += uint32(update.payload)
    } })
  }

  private validateOutgoing(message: Frame): void {
    if ((this.noise || this.handshake) &&
        message.payload.length > MAX_RECORD_BODY_SIZE - FRAME_HEADER_SIZE - NOISE_TAG_SIZE) {
      throw new RangeError('Frame exceeds Noise record limit')
    }
    encodeFrame(message)
  }

  private enqueue(entry: Outbound): void {
    if (this.control.length >= MAX_CONTROL) {
      this.finish(new MuxError(ErrorCode.INTERNAL_ERROR, 'Control queue overflow'))
      return
    }
    this.control.push(entry)
    this.wake()
  }

  private wake(): void {
    if (this.pumping || this.phase === 'closed' || this.phase === 'closing') return
    this.pumping = true
    queueMicrotask(() => { void this.pump() })
  }

  private async pump(): Promise<void> {
    try {
      while (this.phase !== 'closed') {
        if (this.phase === 'closing') {
          this.sendTerminal()
          break
        }
        const control = this.control.shift()
        if (control) {
          const bytes = 'frame' in control ? this.record(control.frame) : control.bytes
          control.beforeSend?.()
          await this.send(bytes)
          continue
        }
        if (this.phase !== 'ready') break
        // A FIN has control priority, but cannot overtake DATA from its own stream.
        let ending: Stream | undefined
        for (const stream of this.streams.values()) {
          if (this.canSend(stream) && !stream.sentFin && stream.finishing && !stream.writes.length) {
            ending = stream
            break
          }
        }
        if (ending) {
          await this.send(this.record(frame(FrameType.FIN, ending.id)))
          ending.sentFin = true
          ending.finishing!.resolve()
          this.releaseIfFinished(ending)
          continue
        }
        const stream = this.chooseData()
        if (!stream) break
        const write = stream.writes[0]
        const size = Math.min(MAX_DATA_PAYLOAD_SIZE, this.sendWindow, stream.sendWindow, write.bytes.length - write.offset)
        this.sendWindow -= size
        stream.sendWindow -= size
        const bytes = write.bytes.subarray(write.offset, write.offset + size)
        write.offset += size
        await this.send(this.record(frame(FrameType.DATA, stream.id, bytes, stream.priority)))
        if (write.offset === write.bytes.length) {
          stream.writes.shift()
          write.resolve()
        }
      }
      if (this.localGoAway && !this.streams.size && !this.control.length) this.finish(this.localGoAway)
    } catch {
      this.finish(this.terminal ?? new MuxError(ErrorCode.INTERNAL_ERROR, 'Mux send failed'))
    } finally {
      this.pumping = false
    }
  }

  private canSend(stream: Stream): boolean {
    return stream.local || stream.acknowledged
  }

  private chooseData(): Stream | undefined {
    if (!this.sendWindow) return
    let chosen: Stream | undefined
    for (const candidate of this.streams.values()) {
      if (!this.canSend(candidate) || !candidate.sendWindow || !candidate.writes.length) continue
      if (!chosen || candidate.priority < chosen.priority) {
        chosen = candidate
      } else if (candidate.priority === chosen.priority) {
        const last = this.lastScheduled[candidate.priority]
        const wraps = candidate.id <= last
        const chosenWraps = chosen.id <= last
        if (wraps === chosenWraps ? candidate.id < chosen.id : !wraps) chosen = candidate
      }
    }
    if (chosen) this.lastScheduled[chosen.priority] = chosen.id
    return chosen
  }

  private record(message: Frame): Uint8Array {
    const bytes = encodeFrame(message)
    return encodeRecord(this.noise ? this.noise.encrypt(bytes) : bytes)
  }

  private async send(bytes: Uint8Array): Promise<void> {
    this.lastSent = this.clock.now()
    this.sending = true
    try {
      await this.transport.send(bytes)
    } finally {
      this.sending = false
    }
  }

  private goAwayFrame(code: ErrorCode, reason: string): Frame {
    return frame(FrameType.GOAWAY, 0, fields([this.lastAccepted, code], encoder.encode(reason)))
  }

  private abort(error: MuxError): void {
    if (this.phase === 'closed' || this.phase === 'closing') return
    if (this.phase === 'handshake' || (this.sending && error.code === ErrorCode.TIMEOUT)) {
      this.finish(error)
      return
    }
    this.phase = 'closing'
    this.terminal = error
    for (const stream of this.streams.values()) this.drop(stream, error)
    if (this.sending) {
      // Preserve carrier order, but an already stalled send must not keep the session alive forever.
      this.stopTimer?.()
      this.stopTimer = this.clock.schedule(DRAIN_TIMEOUT, () => this.finish(error))
    } else {
      this.sendTerminal()
    }
  }

  private sendTerminal(): void {
    const error = this.terminal!
    // Put the terminal record on the carrier before closing; don't wait for it to drain.
    try {
      void this.send(this.record(this.goAwayFrame(error.code, ''))).catch(() => {})
    } catch {
      // Encryption failure (including nonce exhaustion) precludes sending a GOAWAY.
    } finally {
      this.finish(error)
    }
  }

  private finish(error: MuxError): void {
    if (this.phase === 'closed') return
    this.phase = 'closed'
    this.terminal = error
    this.stopTimer?.()
    this.control.length = 0
    this.credits.clear()
    this.peerIdRanges.length = 0
    this.handshake = undefined
    this.noise = undefined
    this.authPayload = undefined
    this.peerKey = undefined
    this.readyState.reject(error)
    for (const stream of this.streams.values()) this.drop(stream, error)
    this.closedState.resolve(error)
    this.transport.close()
  }

  private armTimer(): void {
    this.stopTimer?.()
    if (this.phase === 'closed' || this.phase === 'closing') return
    const deadline = this.phase === 'ready'
      ? Math.min(this.drainDeadline, this.lastReceived + RECEIVE_TIMEOUT,
        Math.max(this.lastReceived, this.lastSent) + PING_INTERVAL)
      : this.phaseDeadline
    this.stopTimer = this.clock.schedule(Math.max(0, deadline - this.clock.now()), () => this.tick())
  }

  private negotiationExpired(): boolean {
    if ((this.phase === 'handshake' || this.phase === 'auth') && this.clock.now() >= this.phaseDeadline) {
      this.abort(new MuxError(ErrorCode.TIMEOUT, `Mux ${this.phase} timeout`))
      return true
    }
    return false
  }

  private tick(): void {
    const now = this.clock.now()
    if (this.phase === 'ready') {
      if (now >= this.drainDeadline) {
        this.finish(this.localGoAway!)
        return
      }
      if (now >= this.lastReceived + RECEIVE_TIMEOUT) {
        this.abort(new MuxError(ErrorCode.TIMEOUT, 'Mux receive timeout'))
        return
      }
      if (now >= Math.max(this.lastReceived, this.lastSent) + PING_INTERVAL) {
        this.lastSent = now
        const ping = new Uint8Array(8)
        new DataView(ping.buffer).setBigUint64(0, BigInt(Math.floor(now)))
        this.enqueue({ frame: frame(FrameType.PING, 0, ping) })
      }
    } else if (this.negotiationExpired()) {
      return
    }
    this.armTimer()
  }
}
