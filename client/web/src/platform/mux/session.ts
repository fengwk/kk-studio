import {
  BATCH_CREDIT_FLAG, decodeFrame, encodeFrame, encodeRecord, ErrorCode, FrameType,
  FRAME_HEADER_SIZE, isOpenName, MAX_DATA_PAYLOAD_SIZE, MAX_RECORD_BODY_SIZE, RECORD_HEADER_SIZE, RecordDecoder, utf8Decoder,
} from './frame'
import type { Frame } from './frame'
import { NoiseHandshake } from './noise'
import type { NoiseOptions, NoiseTransport } from './noise'

const STREAM_WINDOW = 262_144
const CONNECTION_WINDOW = 1_048_576
const BATCH_PRIORITY = 2
const BATCH_WINDOW = 256 * 1024
const TIER_QUANTA = [8, 4, 1].map(weight => weight * MAX_DATA_PAYLOAD_SIZE)
const MAX_WINDOW = 0x7fff_ffff
const NOISE_TAG_SIZE = 16
const MAX_STREAM_ID = 0xffff_ffff
const MAX_STREAMS_PER_SIDE = 128
const MAX_CONTROL = 1024
const NEGOTIATION_TIMEOUT = 10_000
const PING_INTERVAL = 15_000
const RECEIVE_TIMEOUT = 45_000
const DRAIN_TIMEOUT = 30_000
const EMPTY = new Uint8Array()
const encoder = new TextEncoder()

export interface MuxTransport {
  /** Carrier send limit in bytes, including the record length prefix. */
  readonly maxRecordSize?: number
  /** Send one record. Do not resolve until another record can be submitted. */
  send(record: Uint8Array): void | Promise<void>
  /** Ends the output of a drained session so that the peer can still read every record sent. `close` follows within 30 seconds. */
  end?(): void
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
  /** Zero until a local OPEN is submitted to the carrier. */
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
  constructor(readonly code: number, message: string) {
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
  readonly completion = deferred<void>()
  readonly closed = this.completion.promise
  readonly acknowledgement = deferred<Uint8Array>()
  readonly accepted = observe(this.acknowledgement.promise)
  readonly writes: Write[] = []
  finishing?: ReturnType<typeof deferred<void>>
  sendWindow = STREAM_WINDOW
  receiveWindow = STREAM_WINDOW
  acceptQueued = false
  acknowledged = false
  sentFin = false
  receivedFin = false
  private failure?: MuxError
  private buffer: Uint8Array[] = []
  private bufferHead = 0
  private readers: ReturnType<typeof deferred<Uint8Array | undefined>>[] = []

  constructor(
    public id: number,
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
    this.completion.resolve()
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

type Outbound =
  | { bytes: Uint8Array }
  | { frame: Frame; beforeSend?: () => void }
  | { open: Stream; payload: Uint8Array }
type Phase = 'handshake' | 'auth' | 'ready' | 'closing' | 'closed'

export class MuxSession {
  private readonly readyState = deferred<Uint8Array>()
  /** Resolves after authentication, with the peer's AUTH_ACK payload for an initiator. */
  readonly ready = observe(this.readyState.promise)
  private readonly drainingState = deferred<void>()
  /** Resolves when the session stops opening streams: GOAWAY in either direction, or closure. */
  readonly draining = this.drainingState.promise
  private readonly closedState = deferred<MuxError>()
  /** Resolves on closure with the terminal error; read by the WebRTC browser probe and session close tests. */
  readonly closed = this.closedState.promise
  private readonly records = new RecordDecoder()
  private readonly clock: MuxClock
  private readonly initiator: boolean
  private readonly maxDataPayload: number
  private readonly maxFramePayload: number
  private readonly onStream: MuxSessionOptions['onStream']
  private readonly authenticate?: Authenticate
  private authPayload?: Uint8Array
  private peerKey?: Uint8Array
  private control: Outbound[] = []
  private readonly credits = new Map<number, Frame>()
  private readonly streams = new Map<number, Stream>()
  private readonly pendingOpens = new Set<Stream>()
  private readonly lastScheduled = [0, 0, 0]
  private tier = 0
  private tierRemaining = TIER_QUANTA[0]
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
  private localStreams = 0
  private pingQueued = false
  private lastLocalId = 0
  private sendWindow = CONNECTION_WINDOW
  private receiveWindow = CONNECTION_WINDOW
  private sendBatchWindow = BATCH_WINDOW
  private receiveBatchWindow = BATCH_WINDOW
  private peerGoAway?: { lastId: number; error: MuxError }
  private localGoAway?: MuxError
  private terminal?: MuxError
  private pumping = false
  private sending = false

  constructor(private readonly transport: MuxTransport, options: MuxSessionOptions) {
    this.initiator = options.initiator
    const recordLimit = Math.min(MAX_RECORD_BODY_SIZE + RECORD_HEADER_SIZE, transport.maxRecordSize ?? Infinity)
    this.maxFramePayload = recordLimit - RECORD_HEADER_SIZE - FRAME_HEADER_SIZE - (options.profile === 'noise' ? NOISE_TAG_SIZE : 0)
    this.maxDataPayload = Math.min(MAX_DATA_PAYLOAD_SIZE, this.maxFramePayload)
    if (!Number.isSafeInteger(recordLimit) || this.maxDataPayload < 1 || (options.profile === 'noise' && recordLimit < 98)) {
      throw new RangeError('Carrier record limit is too small for Mux')
    }
    this.onStream = options.onStream
    this.clock = options.clock ?? systemClock
    this.lastReceived = this.lastSent = this.clock.now()
    if (options.profile === 'noise') {
      this.phase = 'handshake'
      this.phaseDeadline = this.clock.now() + NEGOTIATION_TIMEOUT
      if (options.initiator) {
        // Snapshot the opaque auth payload before the asynchronous handshake.
        this.validateOutgoing(frame(FrameType.AUTH, 0, options.auth))
        this.authPayload = options.auth.slice()
      } else {
        this.authenticate = options.authenticate
      }
      this.handshake = new NoiseHandshake(options)
      if (options.initiator) {
        try {
          this.enqueue({ bytes: encodeRecord(this.handshake.writeMessage()) })
        } catch (error) {
          this.handshake.clear()
          throw error
        }
      }
    } else {
      this.phase = 'ready'
      this.readyState.resolve(EMPTY)
    }
    this.armTimer()
  }

  openStream(type: string, params = EMPTY, priority = 1): MuxStream & { readonly closed: Promise<void> } {
    if (this.phase !== 'ready' || this.localGoAway || this.peerGoAway !== undefined) {
      throw new MuxError(ErrorCode.REFUSED_STREAM, 'Session is not accepting new streams')
    }
    if (this.localStreams >= MAX_STREAMS_PER_SIDE) {
      throw new MuxError(ErrorCode.TOO_MANY_STREAMS, 'Local stream limit reached')
    }
    if (this.nextStreamId(true) > MAX_STREAM_ID) {
      this.goAway(ErrorCode.NO_ERROR, 'Stream IDs exhausted')
      throw new MuxError(ErrorCode.REFUSED_STREAM, 'Stream IDs exhausted')
    }
    if (!isOpenName(type)) throw new TypeError('Invalid stream type')
    const payload = new Uint8Array(1 + type.length + params.length)
    payload[0] = type.length
    payload.set(encoder.encode(type), 1)
    payload.set(params, 1 + type.length)
    this.validateOutgoing(frame(FrameType.OPEN, this.nextStreamId(true), payload, priority))
    const stream = this.makeStream(0, type, params, priority, true)
    this.enqueue({ open: stream, payload })
    return stream
  }

  /** Feed bytes in carrier order, irrespective of carrier message boundaries. */
  receive(chunk: Uint8Array): void {
    if (this.phase === 'closed' || this.phase === 'closing') return
    if (this.expired()) return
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
    this.finish(this.terminal ?? this.peerGoAway?.error ?? this.localGoAway ??
      new MuxError(ErrorCode.STREAM_CLOSED, 'Transport closed'))
  }

  goAway(code = ErrorCode.NO_ERROR, reason = '', drainTimeout = DRAIN_TIMEOUT): void {
    if (this.phase === 'closed' || this.phase === 'closing' || this.localGoAway) return
    const message = this.goAwayFrame(code, reason)
    this.validateOutgoing(message)
    const error = new MuxError(code, reason)
    if (this.phase !== 'ready') {
      this.abort(error)
      return
    }
    this.localGoAway = error
    this.drainingState.resolve()
    this.drainDeadline = this.clock.now() + drainTimeout
    this.refusePendingOpens()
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
        if (this.phase !== 'auth' || this.expired()) return
        if (ack == null) {
          this.abort(new MuxError(ErrorCode.UNAUTHORIZED, 'Authentication rejected'))
          return
        }
        const reply = frame(FrameType.AUTH_ACK, 0, ack.slice())
        this.validateOutgoing(reply)
        this.enqueue({ frame: reply, beforeSend: () => this.markReady(EMPTY) })
      }).catch(() => {
        if (this.phase === 'auth' && !this.expired()) {
          this.abort(new MuxError(ErrorCode.UNAUTHORIZED, 'Authentication failed'))
        }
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
      const increment = uint32(payload)
      if (message.flags === BATCH_CREDIT_FLAG) {
        if (this.sendBatchWindow + increment > BATCH_WINDOW) {
          throw new MuxError(ErrorCode.FLOW_CONTROL_ERROR, 'Batch window overflow')
        }
        this.sendBatchWindow += increment
      }
      this.sendWindow = this.increaseWindow(this.sendWindow, increment)
      this.wake()
      return
    }
    if (streamId > (this.isLocal(streamId) ? this.lastLocalId : this.lastPeerId)) {
      throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Frame for an unopened stream')
    }
    const stream = this.streams.get(streamId)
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
          this.drop(stream, new MuxError(uint32(payload), utf8Decoder.decode(payload.subarray(4))))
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
        (this.peerGoAway && lastId > this.peerGoAway.lastId)) {
      throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Invalid GOAWAY stream ID')
    }
    const error = new MuxError(uint32(payload, 4), utf8Decoder.decode(payload.subarray(8)))
    if (this.phase === 'auth') {
      this.finish(error)
      return
    }
    this.peerGoAway = { lastId, error }
    this.drainingState.resolve()
    this.refusePendingOpens()
    for (const stream of this.streams.values()) {
      if (stream.local && stream.id > lastId) {
        this.drop(stream, new MuxError(ErrorCode.REFUSED_STREAM, 'Stream was not processed before GOAWAY'))
      }
    }
  }

  private refusePendingOpens(): void {
    for (const stream of this.pendingOpens) {
      this.drop(stream, new MuxError(ErrorCode.REFUSED_STREAM, 'Stream was not opened before GOAWAY'))
    }
  }

  private isLocal(id: number): boolean {
    return id % 2 === (this.initiator ? 1 : 0)
  }

  private nextStreamId(local: boolean): number {
    const last = local ? this.lastLocalId : this.lastPeerId
    return last ? last + 2 : local === this.initiator ? 1 : 2
  }

  private receiveOpen(message: Frame): void {
    const { streamId, payload, priority } = message
    if (streamId !== this.nextStreamId(false)) {
      throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Invalid peer stream ID')
    }
    this.lastPeerId = streamId
    const listener = this.onStream
    if (this.localGoAway || this.peerStreams >= MAX_STREAMS_PER_SIDE || !listener) {
      const code = this.localGoAway ? ErrorCode.REFUSED_STREAM : this.peerStreams >= MAX_STREAMS_PER_SIDE
        ? ErrorCode.TOO_MANY_STREAMS : ErrorCode.UNSUPPORTED_STREAM_TYPE
      this.enqueue({ frame: frame(FrameType.RST, streamId, fields([code])) })
      return
    }
    const nameEnd = payload[0] + 1
    const stream = this.makeStream(streamId, utf8Decoder.decode(payload.subarray(1, nameEnd)),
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
    const batch = priority === BATCH_PRIORITY
    if (batch) {
      this.receiveBatchWindow -= payload.length
      if (this.receiveBatchWindow < 0) throw new MuxError(ErrorCode.FLOW_CONTROL_ERROR, 'Batch window exceeded')
    }
    if (stream) {
      if (stream.priority !== priority || stream.receivedFin || (stream.local && !stream.acknowledged)) {
        throw new MuxError(ErrorCode.PROTOCOL_ERROR, 'Unexpected DATA')
      }
      stream.receiveWindow -= payload.length
      if (stream.receiveWindow < 0) throw new MuxError(ErrorCode.FLOW_CONTROL_ERROR, 'Stream window exceeded')
      stream.receive(payload)
    }
    this.credit(0, payload.length, batch ? BATCH_CREDIT_FLAG : 0)
  }

  private makeStream(id: number, type: string, params: Uint8Array, priority: number, local: boolean): Stream {
    const stream = new Stream(id, type, params, priority, local, {
      accept: (stream, ack) => this.acceptStream(stream, ack),
      reset: (stream, code, reason) => this.resetStream(stream, code, reason),
      consumed: (stream, size) => { if (this.streams.has(stream.id)) this.credit(stream.id, size) },
      wake: () => this.wake(),
    })
    if (local) {
      this.pendingOpens.add(stream)
      this.localStreams++
    } else {
      this.streams.set(id, stream)
      this.peerStreams++
    }
    return stream
  }

  private acceptStream(stream: Stream, params: Uint8Array): void {
    if (stream.local || stream.acceptQueued || !this.streams.has(stream.id)) {
      throw new MuxError(ErrorCode.STREAM_CLOSED, 'Cannot accept stream')
    }
    const ack = frame(FrameType.OPEN_ACK, stream.id, params.slice())
    this.validateOutgoing(ack)
    stream.acceptQueued = true
    this.enqueue({ frame: ack, beforeSend: () => {
      this.lastAccepted = Math.max(this.lastAccepted, stream.id)
      stream.acknowledge(ack.payload.slice())
    } })
  }

  private resetStream(stream: Stream, code: ErrorCode, reason: string): void {
    if (!stream.id) {
      this.drop(stream, new MuxError(code, reason))
      return
    }
    if (!this.streams.has(stream.id)) return
    const reset = frame(FrameType.RST, stream.id, fields([code], encoder.encode(reason)))
    this.validateOutgoing(reset)
    this.drop(stream, new MuxError(code, reason))
    this.enqueue({ frame: reset })
  }

  private drop(stream: Stream, error?: MuxError): void {
    if (!(stream.id ? this.streams.delete(stream.id) : this.pendingOpens.delete(stream))) return
    stream.completion.resolve()
    if (error) {
      // Do not send an OPEN, ACK or window credit for a stream cancelled before submission.
      this.control = this.control.filter(entry => 'open' in entry ? entry.open !== stream :
        !('frame' in entry && stream.id !== 0 && entry.frame.streamId === stream.id))
      if (stream.id) this.credits.delete(stream.id)
    }
    if (stream.local) this.localStreams--
    else this.peerStreams--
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

  private credit(id: number, increment: number, flags = 0): void {
    // The two connection update kinds must never coalesce with each other.
    const key = flags === BATCH_CREDIT_FLAG ? -1 : id
    const pending = this.credits.get(key)
    if (pending) {
      new DataView(pending.payload.buffer).setUint32(0, uint32(pending.payload) + increment)
      return
    }
    const update = frame(FrameType.WINDOW_UPDATE, id, fields([increment]), 0, flags)
    this.credits.set(key, update)
    this.enqueue({ frame: update, beforeSend: () => {
      this.credits.delete(key)
      const size = uint32(update.payload)
      if (id === 0) {
        this.receiveWindow += size
        if (flags === BATCH_CREDIT_FLAG) this.receiveBatchWindow += size
      } else {
        const stream = this.streams.get(id)
        if (stream) stream.receiveWindow += size
      }
    } })
  }

  private validateOutgoing(message: Frame): void {
    if (message.payload.length > this.maxFramePayload) {
      throw new RangeError('Frame exceeds carrier record limit')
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
        if (this.expired()) break
        const control = this.control.shift()
        if (control) {
          if ('open' in control) {
            const { open, payload } = control
            const id = this.nextStreamId(true)
            if (id > MAX_STREAM_ID) {
              this.goAway(ErrorCode.NO_ERROR, 'Stream IDs exhausted')
              continue
            }
            const bytes = this.record(frame(FrameType.OPEN, id, payload, open.priority))
            this.pendingOpens.delete(open)
            open.id = this.lastLocalId = id
            this.streams.set(id, open)
            await this.send(bytes)
          } else if ('bytes' in control) {
            await this.send(control.bytes)
          } else if (control.frame.type === FrameType.PING && control.frame.flags === 0) {
            // Suppress a queued keepalive if the carrier became active before it could leave.
            this.pingQueued = false
            const send = this.clock.now() >= this.idleDeadline()
              ? this.send(this.record(control.frame)) : undefined
            this.armTimer()
            await send
          } else {
            const bytes = this.record(control.frame)
            control.beforeSend?.()
            await this.send(bytes)
          }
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
          const stream = ending
          await this.send(this.record(frame(FrameType.FIN, stream.id)), () => {
            stream.sentFin = true
            stream.finishing!.resolve()
            this.releaseIfFinished(stream)
          })
          continue
        }
        const stream = this.chooseData()
        if (!stream) break
        const write = stream.writes[0]
        const batch = stream.priority === BATCH_PRIORITY
        const size = Math.min(this.maxDataPayload, this.sendWindow, stream.sendWindow, write.bytes.length - write.offset,
          this.tierRemaining, batch ? this.sendBatchWindow : Infinity)
        this.tierRemaining -= size
        if (batch) this.sendBatchWindow -= size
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
      if (this.localGoAway && !this.streams.size && !this.control.length) this.finish(this.localGoAway, true)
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
    if (!this.tierRemaining) this.advanceTier()
    for (let visited = 0; visited < TIER_QUANTA.length; visited++) {
      const chosen = this.chooseTierStream()
      if (chosen) {
        this.lastScheduled[this.tier] = chosen.id
        return chosen
      }
      this.advanceTier()
    }
  }

  private advanceTier(): void {
    this.tier = (this.tier + 1) % TIER_QUANTA.length
    this.tierRemaining = TIER_QUANTA[this.tier]
  }

  private chooseTierStream(): Stream | undefined {
    if (this.tier === BATCH_PRIORITY && !this.sendBatchWindow) return
    const last = this.lastScheduled[this.tier]
    let chosen: Stream | undefined
    for (const candidate of this.streams.values()) {
      if (candidate.priority !== this.tier || !this.canSend(candidate) || !candidate.sendWindow || !candidate.writes.length) continue
      const wraps = candidate.id <= last
      if (!chosen || (wraps === (chosen.id <= last) ? candidate.id < chosen.id : !wraps)) chosen = candidate
    }
    return chosen
  }

  private record(message: Frame): Uint8Array {
    const bytes = encodeFrame(message)
    return encodeRecord(this.noise ? this.noise.encrypt(bytes) : bytes)
  }

  private async send(bytes: Uint8Array, submitted?: () => void): Promise<void> {
    this.lastSent = this.clock.now()
    this.sending = true
    try {
      const drain = this.transport.send(bytes)
      submitted?.()
      await drain
    } finally {
      this.sending = false
    }
  }

  private goAwayFrame(code: ErrorCode, reason: string): Frame {
    return frame(FrameType.GOAWAY, 0, fields([this.lastAccepted, code], encoder.encode(reason)))
  }

  private abort(error: MuxError): void {
    if (this.phase === 'closed' || this.phase === 'closing') return
    if (this.phase === 'handshake') {
      this.finish(error)
      return
    }
    this.phase = 'closing'
    this.terminal = error
    this.drainingState.resolve()
    for (const stream of this.pendingOpens) this.drop(stream, error)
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

  private finish(error: MuxError, drained = false): void {
    if (this.phase === 'closed') return
    this.phase = 'closed'
    this.terminal = error
    this.stopTimer?.()
    this.control.length = 0
    this.credits.clear()
    this.handshake?.clear()
    this.noise?.clear()
    this.handshake = undefined
    this.noise = undefined
    this.authPayload = undefined
    this.peerKey = undefined
    this.readyState.reject(error)
    for (const stream of this.pendingOpens) this.drop(stream, error)
    for (const stream of this.streams.values()) this.drop(stream, error)
    this.drainingState.resolve()
    this.closedState.resolve(error)
    if (!drained || !this.transport.end) {
      this.transport.close()
      return
    }
    this.transport.end()
    this.clock.schedule(DRAIN_TIMEOUT, () => this.transport.close())
  }

  private armTimer(): void {
    this.stopTimer?.()
    if (this.phase === 'closed' || this.phase === 'closing') return
    const deadline = this.phase === 'ready'
      ? Math.min(this.drainDeadline, this.lastReceived + RECEIVE_TIMEOUT,
        this.pingQueued ? Infinity : this.idleDeadline())
      : this.phaseDeadline
    this.stopTimer = this.clock.schedule(Math.max(0, deadline - this.clock.now()), () => this.tick())
  }

  private idleDeadline(): number {
    return Math.max(this.lastReceived, this.lastSent) + PING_INTERVAL
  }

  private expired(): boolean {
    const now = this.clock.now()
    if ((this.phase === 'handshake' || this.phase === 'auth') && now >= this.phaseDeadline) {
      this.finish(new MuxError(ErrorCode.TIMEOUT, `Mux ${this.phase} timeout`))
      return true
    }
    if (this.phase === 'ready') {
      if (now >= this.lastReceived + RECEIVE_TIMEOUT) {
        this.finish(new MuxError(ErrorCode.TIMEOUT, 'Mux receive timeout'))
        return true
      }
      if (now >= this.drainDeadline) {
        this.finish(this.localGoAway!)
        return true
      }
    }
    return false
  }

  private tick(): void {
    if (this.expired()) return
    const now = this.clock.now()
    if (this.phase === 'ready' && !this.pingQueued && now >= this.idleDeadline()) {
      this.pingQueued = true
      const ping = new Uint8Array(8)
      new DataView(ping.buffer).setBigUint64(0, BigInt(Math.floor(now)))
      this.enqueue({ frame: frame(FrameType.PING, 0, ping) })
    }
    this.armTimer()
  }
}
