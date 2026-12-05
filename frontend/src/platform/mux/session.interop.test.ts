// @vitest-environment node
import { spawn } from 'node:child_process'
import { isAbsolute } from 'node:path'
import { x25519 } from '@noble/curves/ed25519.js'
import { afterEach, describe, expect, it } from 'vitest'
import { decodeFrame, ErrorCode, FrameType, MAX_DATA_PAYLOAD_SIZE, RecordDecoder } from './frame'
import type { Frame } from './frame'
import { MuxSession } from './session'
import type { MuxIncomingStream, MuxSessionOptions, MuxStream } from './session'

const peerPath = process.env.MUX_INTEROP_PEER
const AUTH = new TextEncoder().encode('interop-auth')
const ACK = new TextEncoder().encode('interop-ack')
const initiatorPrivate = new Uint8Array(32).fill(1)
const responderPrivate = new Uint8Array(32).fill(2)
const encoder = new TextEncoder()
const STREAM_WINDOW = 262_144
const CONNECTION_WINDOW = 1_048_576
const running: Peer[] = []

type Direction = 'sent' | 'received'
type FrameWaiter = {
  direction: Direction
  predicate: (frame: Frame) => boolean
  resolve: (frame: Frame) => void
  reject: (error: Error) => void
}

function bounded<T>(promise: Promise<T>, message: string, ms = 15_000): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`Timed out: ${message}`)), ms)
    promise.then(value => {
      clearTimeout(timer)
      resolve(value)
    }, error => {
      clearTimeout(timer)
      reject(error)
    })
  })
}

function uint32At(payload: Uint8Array, offset = 0): number {
  return new DataView(payload.buffer, payload.byteOffset, payload.byteLength).getUint32(offset)
}

function decodeRecord(record: Uint8Array): Frame {
  const decoder = new RecordDecoder()
  const frames = [...decoder.push(record)].map(decodeFrame)
  if (frames.length !== 1) throw new Error(`Expected one complete Mux record; received ${frames.length}`)
  return frames[0]
}

class Peer {
  readonly process: ReturnType<typeof spawn>
  readonly streams: MuxIncomingStream[] = []
  readonly errors: string[] = []
  readonly frames: Record<Direction, Frame[]> = { sent: [], received: [] }
  readonly session: MuxSession
  private readonly exitPromise: Promise<{ code: number | null; signal: NodeJS.Signals | null }>
  private streamSignal?: { promise: Promise<void>; resolve: () => void }
  private readonly frameWaiters: FrameWaiter[] = []
  private ended?: Error
  private closed = false
  private stopPromise?: Promise<void>

  constructor(role: 'initiator' | 'responder', profile: 'noise' | 'plain') {
    this.process = spawn(peerPath!, [role, profile], { stdio: ['pipe', 'pipe', 'pipe'] })
    const stdin = this.process.stdin!
    const stdout = this.process.stdout!
    this.exitPromise = new Promise(resolve => {
      this.process.once('close', (code, signal) => {
        if (!this.closed && code !== 0) {
          this.fail(new Error(`Mux peer exited (${code ?? signal}): ${this.stderrOutput()}`))
        }
        resolve({ code, signal })
      })
    })
    this.process.stderr!.setEncoding('utf8').on('data', (text: string) => this.errors.push(text))
    stdin.on('error', error => this.fail(error))
    stdout.on('data', (chunk: Buffer) => {
      const bytes = new Uint8Array(chunk)
      if (profile === 'plain') {
        try {
          for (const body of this.receiveDecoder.push(bytes)) this.observe('received', decodeFrame(body))
        } catch (error) {
          this.fail(error instanceof Error ? error : new Error(String(error)))
        }
      }
      this.session.receive(bytes)
    })
    stdout.on('end', () => this.fail(new Error(`Mux peer stdout reached EOF: ${this.stderrOutput()}`)))
    stdout.on('error', error => this.fail(error))
    this.process.on('error', error => this.fail(error))

    const localInitiator = role === 'responder'
    const options: MuxSessionOptions = profile === 'plain'
      ? { profile: 'plaintext', initiator: localInitiator, onStream: stream => this.accept(stream) }
      : localInitiator
        ? {
            profile: 'noise', initiator: true, staticPrivateKey: initiatorPrivate,
            remoteStaticPublicKey: x25519.getPublicKey(responderPrivate), auth: AUTH,
            onStream: stream => this.accept(stream),
          }
        : {
            profile: 'noise', initiator: false, staticPrivateKey: responderPrivate,
            authenticate: (payload, publicKey) => {
              expect(payload).toEqual(AUTH)
              expect(publicKey).toEqual(x25519.getPublicKey(initiatorPrivate))
              return ACK
            },
            onStream: stream => this.accept(stream),
          }
    this.session = new MuxSession({
      send: bytes => new Promise<void>((resolve, reject) => {
        if (profile === 'plain') this.observe('sent', decodeRecord(bytes))
        stdin.write(bytes, error => error ? reject(error) : resolve())
      }),
      close: () => { void this.stop().catch(error => this.errors.push(String(error))) },
    }, options)
  }

  private readonly receiveDecoder = new RecordDecoder()

  stderrOutput(): string {
    return this.errors.join('').trim() || '(empty stderr)'
  }

  private fail(error: Error): void {
    this.ended ??= error
    this.streamSignal?.resolve()
    this.streamSignal = undefined
    for (const waiter of this.frameWaiters.splice(0)) waiter.reject(error)
  }

  private observe(direction: Direction, frame: Frame): void {
    this.frames[direction].push(frame)
    for (let index = this.frameWaiters.length - 1; index >= 0; index--) {
      const waiter = this.frameWaiters[index]
      if (waiter.direction === direction && waiter.predicate(frame)) {
        this.frameWaiters.splice(index, 1)
        waiter.resolve(frame)
      }
    }
  }

  private accept(stream: MuxIncomingStream): void {
    stream.accept()
    this.streams.push(stream)
    this.streamSignal?.resolve()
    this.streamSignal = undefined
  }

  async getStream(type: string): Promise<MuxIncomingStream> {
    return bounded((async () => {
      for (;;) {
        const stream = this.streams.find(candidate => candidate.type === type)
        if (stream) return stream
        if (this.ended) throw this.ended
        this.streamSignal ??= (() => {
          let resolve!: () => void
          const promise = new Promise<void>(yes => { resolve = yes })
          return { promise, resolve }
        })()
        await this.streamSignal.promise
      }
    })(), `incoming ${type} stream`)
  }

  async waitForFrame(direction: Direction, predicate: (frame: Frame) => boolean, message: string): Promise<Frame> {
    const existing = this.frames[direction].find(predicate)
    if (existing) return existing
    if (this.ended) throw this.ended
    const waiterPromise = new Promise<Frame>((resolve, reject) => {
      this.frameWaiters.push({ direction, predicate, resolve, reject })
    })
    try {
      return await bounded(waiterPromise, message)
    } finally {
      const index = this.frameWaiters.findIndex(waiter => waiter.predicate === predicate)
      if (index !== -1) this.frameWaiters.splice(index, 1)
    }
  }

  async waitForDataBytes(direction: Direction, streamId: number, byteCount: number): Promise<void> {
    const received = () => this.frames[direction]
      .filter(frame => frame.type === FrameType.DATA && frame.streamId === streamId)
      .reduce((total, frame) => total + frame.payload.length, 0)
    if (received() >= byteCount) return
    await this.waitForFrame(direction, () => received() >= byteCount, `${direction} DATA bytes on stream ${streamId}`)
  }

  async stop(): Promise<void> {
    this.stopPromise ??= this.stopProcess()
    return this.stopPromise
  }

  private async stopProcess(): Promise<void> {
    this.closed = true
    this.process.stdin?.end()
    try {
      await bounded(this.exitPromise, 'Mux peer graceful shutdown', 1_000)
    } catch {
      if (this.process.exitCode === null) {
        try {
          this.process.kill()
        } catch {
          // The process may have exited between the exitCode check and kill.
        }
      }
      try {
        await bounded(this.exitPromise, `Mux peer termination (${this.stderrOutput()})`, 5_000)
      } catch (error) {
        throw new Error(`Could not stop Mux peer: ${this.stderrOutput()}`, { cause: error })
      }
    }
  }
}

afterEach(async () => {
  const peers = running.splice(0)
  for (const peer of peers) peer.session.close()
  await Promise.all(peers.map(peer => peer.stop()))
})

async function startPeer(role: 'initiator' | 'responder', profile: 'noise' | 'plain'): Promise<Peer> {
  if (!peerPath || !isAbsolute(peerPath)) throw new Error('MUX_INTEROP_PEER must be an absolute executable path')
  const peer = new Peer(role, profile)
  running.push(peer)
  try {
    await bounded(peer.session.ready, 'Mux authentication')
    if (profile === 'noise' && role === 'responder') {
      expect(await peer.session.ready).toEqual(ACK)
    }
  } catch (error) {
    throw new Error(`Could not start Go Mux peer: ${String(error)}; stderr: ${peer.stderrOutput()}`, { cause: error })
  }
  return peer
}

async function echo(stream: MuxStream, payload: Uint8Array): Promise<void> {
  await bounded(stream.accepted, 'OPEN_ACK')
  const reading = (async () => {
    const parts: Uint8Array[] = []
    for await (const part of stream) parts.push(part)
    return concat(parts)
  })()
  const sending = async () => {
    await stream.write(payload)
    await stream.closeWrite()
  }
  const [echoed] = await bounded(Promise.all([reading, sending()]), 'echo exchange and FIN', 30_000)
  expect(Buffer.from(echoed).equals(payload)).toBe(true)
}

function concat(parts: Uint8Array[]): Uint8Array {
  const result = new Uint8Array(parts.reduce((size, part) => size + part.length, 0))
  let offset = 0
  for (const part of parts) {
    result.set(part, offset)
    offset += part.length
  }
  return result
}

describe.skipIf(!peerPath)('Go Mux peer interop', () => {
  it.each([
    { role: 'responder' as const, profile: 'noise' as const },
    { role: 'initiator' as const, profile: 'noise' as const },
    { role: 'responder' as const, profile: 'plain' as const },
  ])('authenticates and echoes in $profile profile with Go as $role', async ({ role, profile }) => {
    const peer = await startPeer(role, profile)
    const small = peer.session.openStream('echo')
    await echo(small, encoder.encode('both directions and FIN half-close'))

    const maximum = new Uint8Array(MAX_DATA_PAYLOAD_SIZE).map((_, index) => index % 251)
    const maxStream = peer.session.openStream('echo')
    await echo(maxStream, maximum)

    const large = new Uint8Array(CONNECTION_WINDOW + 51_547).map((_, index) => (index * 31 + 17) % 256)
    const largeStream = peer.session.openStream('echo')
    await echo(largeStream, large)
    if (profile === 'plain') {
      for (const direction of ['sent', 'received'] as const) {
        const frames = peer.frames[direction]
        expect(frames.some(frame => frame.type === FrameType.DATA &&
          frame.streamId === maxStream.id && frame.payload.length === MAX_DATA_PAYLOAD_SIZE)).toBe(true)
        // A transfer beyond both initial windows needs credit on both levels in each direction.
        for (const [id, window] of [[0, CONNECTION_WINDOW], [largeStream.id, STREAM_WINDOW]]) {
          const credit = frames.filter(frame => frame.type === FrameType.WINDOW_UPDATE && frame.streamId === id)
            .reduce((sum, frame) => sum + uint32At(frame.payload), 0)
          expect(credit).toBeGreaterThanOrEqual(large.length - window)
        }
      }
    }
  }, 90_000)

  it('observes flow-control blocking until a slow consumer reads', async () => {
    const peer = await startPeer('responder', 'plain')
    const stream = peer.session.openStream('echo')
    await bounded(stream.accepted, 'slow consumer stream acceptance')
    const payload = new Uint8Array(700_321).map((_, index) => index % 239)
    let finished = false
    const writing = stream.write(payload).then(() => { finished = true })
    void writing.catch(() => {})
    await peer.waitForDataBytes('received', stream.id, STREAM_WINDOW)
    expect(peer.frames.sent.some(frame => frame.type === FrameType.WINDOW_UPDATE && frame.streamId === stream.id))
      .toBe(false)
    expect(finished).toBe(false)

    const parts: Uint8Array[] = []
    const reading = (async () => {
      for await (const part of stream) parts.push(part)
    })()
    await bounded(writing, 'writer unblocked by consumer', 30_000)
    await bounded(stream.closeWrite(), 'slow consumer FIN', 30_000)
    await bounded(reading, 'slow consumer echo', 30_000)
    expect(Buffer.from(concat(parts)).equals(payload)).toBe(true)
  }, 60_000)

  it('drives reverse OPEN, peer RST, GOAWAY cutoff and REFUSED_STREAM', async () => {
    // The peer command channel is deliberately an ordinary Mux control stream.
    const peer = await startPeer('responder', 'plain')
    const control = peer.session.openStream('control')
    await bounded(control.accepted, 'control OPEN_ACK')
    await bounded(control.write(encoder.encode('open\n')), 'open command')
    const reverse = await peer.getStream('echo')
    await echo(reverse, encoder.encode('reverse stream'))

    const reset = peer.session.openStream('reset')
    await bounded(reset.accepted, 'reset target acceptance')
    const resetRead = reset[Symbol.asyncIterator]().next()
    const resetError = expect(resetRead).rejects.toMatchObject({ code: ErrorCode.CANCEL, message: '' })
    await bounded(control.write(encoder.encode('reset\n')), 'reset command')
    await bounded(resetError, 'peer RST')

    const accepted = peer.session.openStream('echo')
    await bounded(accepted.accepted, 'accepted pre-GOAWAY stream')
    const pending = peer.session.openStream('pending')
    await bounded(control.write(encoder.encode('goaway\n')), 'GOAWAY command')
    const goAway = await peer.waitForFrame('received', frame => frame.type === FrameType.GOAWAY, 'peer GOAWAY')
    expect(uint32At(goAway.payload)).toBe(accepted.id)
    expect(uint32At(goAway.payload, 4)).toBe(ErrorCode.NO_ERROR)
    await bounded(pending.accepted.then(() => Promise.reject(new Error('pending stream was accepted')),
      error => { expect(error.code).toBe(ErrorCode.REFUSED_STREAM) }), 'GOAWAY refusal')
    const rst = await peer.waitForFrame('received', frame => frame.type === FrameType.RST && frame.streamId === pending.id,
      'peer RST for unacknowledged stream')
    expect(uint32At(rst.payload)).toBe(ErrorCode.REFUSED_STREAM)
    await echo(accepted, encoder.encode('accepted before cutoff remains usable'))
    expect(() => peer.session.openStream('after-goaway')).toThrow()
    await bounded(control.closeWrite(), 'control FIN')
  }, 90_000)
})
