import { x25519 } from '@noble/curves/ed25519.js'
import { afterEach, expect, it, vi } from 'vitest'
import { MuxSession } from './session'
import type { MuxStream } from './session'
import { openRelay, openWithRelayRelocation, RelayTargetRelocated, relayPublicKey } from './relay'

const sessions: MuxSession[] = []
const streams: MuxStream[] = []
const encode = (bytes: Uint8Array) => btoa(Array.from(bytes, byte => String.fromCharCode(byte)).join(''))
const encodeUrl = (bytes: Uint8Array) => encode(bytes).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '')
const decodeUrl = (value: string) => {
  const standard = value.replaceAll('-', '+').replaceAll('_', '/')
  return Uint8Array.from(atob(standard.padEnd(Math.ceil(standard.length / 4) * 4, '=')), c => c.charCodeAt(0))
}
const ticket = Uint8Array.from({ length: 32 }, (_, index) => index + 1)
const targetPrivateKey = Uint8Array.from({ length: 32 }, (_, index) => 200 - index)

class ByteQueue {
  private readonly queued: Uint8Array[] = []
  private readonly readers: Array<(value: Uint8Array | undefined) => void> = []
  private ended = false

  push(value: Uint8Array): void {
    const reader = this.readers.shift()
    if (reader) reader(value)
    else this.queued.push(value)
  }

  end(): void {
    this.ended = true
    this.readers.splice(0).forEach(reader => reader(undefined))
  }

  async *read(): AsyncGenerator<Uint8Array> {
    for (;;) {
      const value = this.queued.shift() ?? await new Promise<Uint8Array | undefined>(resolve => {
        if (this.ended) resolve(undefined)
        else this.readers.push(resolve)
      })
      if (!value) return
      yield value
    }
  }
}

function relayPair(clientAccepted: Promise<Uint8Array> = Promise.resolve(new Uint8Array())): [MuxStream, MuxStream] {
  const clientToServer = new ByteQueue()
  const serverToClient = new ByteQueue()
  const make = (incoming: ByteQueue, outgoing: ByteQueue, accepted: Promise<Uint8Array>): MuxStream => ({
    id: 1,
    type: 'relay',
    priority: 1,
    accepted,
    async write(bytes) { outgoing.push(bytes.slice()) },
    async closeWrite() { outgoing.end() },
    reset() { incoming.end(); outgoing.end() },
    [Symbol.asyncIterator]() { return incoming.read() },
  })
  const client = make(serverToClient, clientToServer, clientAccepted)
  const server = make(clientToServer, serverToClient, Promise.resolve(new Uint8Array()))
  streams.push(client, server)
  return [client, server]
}

async function pump(stream: MuxStream, session: MuxSession): Promise<void> {
  try {
    for await (const bytes of stream) session.receive(bytes)
    session.close()
  } catch {
    session.close()
  }
}

it('relocates once only on a positively identified pre-accept refusal', async () => {
  const marker = new RelayTargetRelocated('old route')
  const routeDrift = vi.fn().mockRejectedValue(marker)
  await expect(openWithRelayRelocation(routeDrift)).rejects.toBe(marker)
  expect(routeDrift).toHaveBeenCalledTimes(2)

  const otherFailure = vi.fn().mockRejectedValue(new Error('disconnected after acceptance'))
  await expect(openWithRelayRelocation(otherFailure)).rejects.toThrow('disconnected after acceptance')
  expect(otherFailure).toHaveBeenCalledOnce()
})

afterEach(() => {
  sessions.splice(0).forEach(session => session.close())
  streams.splice(0).forEach(stream => stream.reset())
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

it('opens a priority-1 relay and authenticates nested Noise with the FILE ticket', async () => {
  const outer = new MuxSession({ send() {}, close() {} }, { profile: 'plaintext', initiator: true })
  sessions.push(outer)
  let acknowledgeRelay!: (payload: Uint8Array) => void
  const relayAck = new Promise<Uint8Array>(resolve => { acknowledgeRelay = resolve })
  const [clientRelay, serverRelay] = relayPair(relayAck)
  const relayWrite = vi.spyOn(clientRelay, 'write')
  const openStream = vi.spyOn(outer, 'openStream').mockImplementation((type, params, priority) => {
    expect(type).toBe('relay')
    expect(priority).toBe(1)
    expect(new TextDecoder().decode(params)).toBe(JSON.stringify({
      ticketRef: 'opaque-reference',
      targetEnvironmentId: 'target-environment',
    }))
    return clientRelay
  })

  let receivedTicket: Uint8Array | undefined
  let receivedPeer: Uint8Array | undefined
  const serverInner = new MuxSession({ send: bytes => serverRelay.write(bytes), close: () => serverRelay.reset() }, {
    profile: 'noise',
    initiator: false,
    staticPrivateKey: targetPrivateKey,
    authenticate(auth, peerKey) {
      receivedTicket = auth
      receivedPeer = peerKey
      return new Uint8Array()
    },
    onStream(stream) { stream.accept() },
  })
  sessions.push(serverInner)
  void pump(serverRelay, serverInner)

  const opening = openRelay(outer, {
    ticket: encodeUrl(ticket),
    ticketRef: 'opaque-reference',
    target: {
      environmentId: 'target-environment',
      instanceId: 'target-instance',
      generation: 'target-generation',
      publicKey: encodeUrl(x25519.getPublicKey(targetPrivateKey)),
    },
  })
  await Promise.resolve()
  expect(relayWrite).not.toHaveBeenCalled()
  acknowledgeRelay(new Uint8Array())
  const { session: inner, route } = await opening
  expect(route).toBe('relay')
  sessions.push(inner)

  expect(relayWrite).toHaveBeenCalled()
  expect(openStream).toHaveBeenCalledOnce()
  expect(receivedTicket).toEqual(ticket)
  expect(receivedPeer).toEqual(decodeUrl(relayPublicKey))
  expect(relayPublicKey).toMatch(/^[A-Za-z0-9_-]{43}$/)

  const outgoing = inner.openStream('file')
  await outgoing.accepted
})
