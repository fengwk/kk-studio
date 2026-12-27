import { afterEach, describe, expect, it, vi } from 'vitest'
import { ErrorCode, MuxSession } from '@/platform/mux'
import type { MuxIncomingStream } from '@/platform/mux'
import { ApplicationEventConnection } from '@/platform/app-events/connection'
import { createApplicationEventMuxChannel } from '@/platform/app-events/channel'
import { ApplicationEventManager } from '@/platform/app-events/manager'

class CarrierSocket {
  readyState = 0
  bufferedAmount = 0
  binaryType = 'blob'
  onopen: (() => void) | null = null
  onmessage: ((event: { data: unknown }) => void) | null = null
  onerror: (() => void) | null = null
  onclose: ((event: { code: number }) => void) | null = null
  private listeners = new Map<string, Set<(event: unknown) => void>>()
  peer!: MuxSession

  addEventListener(type: string, listener: (event: unknown) => void) {
    const listeners = this.listeners.get(type) ?? new Set()
    listeners.add(listener)
    this.listeners.set(type, listeners)
  }

  removeEventListener(type: string, listener: (event: unknown) => void) {
    this.listeners.get(type)?.delete(listener)
  }

  send(record: Uint8Array) {
    this.peer.receive(record)
  }

  close() {
    if (this.readyState === 3) return
    this.readyState = 3
    const event = { code: 1000 }
    this.dispatch('close', event)
    this.onclose?.(event)
  }

  dispatch(type: string, event: unknown) {
    for (const listener of this.listeners.get(type) ?? []) listener(event)
  }

  open() {
    this.readyState = 1
    this.onopen?.()
  }
}

function eventPayload(message: unknown) {
  const json = new TextEncoder().encode(JSON.stringify(message))
  const framed = new Uint8Array(json.length + 4)
  new DataView(framed.buffer).setUint32(0, json.length, false)
  framed.set(json, 4)
  return framed
}

async function settle() {
  await Promise.resolve()
  await Promise.resolve()
}

afterEach(() => vi.useRealTimers())

describe('ApplicationEventConnection over browser Mux', () => {
  it('opens relay carrier streams with exact caller parameters and aborts them', async () => {
    const socket = new CarrierSocket()
    const serverStreams: MuxIncomingStream[] = []
    socket.peer = new MuxSession({
      send(record) { socket.dispatch('message', { data: record.buffer.slice(record.byteOffset, record.byteOffset + record.byteLength) }) },
      close: () => socket.close(),
    }, {
      profile: 'plaintext', initiator: false,
      onStream(stream) {
        if (stream.type === 'events') stream.accept()
        else serverStreams.push(stream)
      }
    })
    const channel = createApplicationEventMuxChannel('ws://test/ws/client', {
      onOpen: () => {}, onMessage: () => {}, onClose: () => {}, onProtocolError: () => {},
    }, () => socket as unknown as WebSocket)
    socket.open()
    await settle()
    const params = new TextEncoder().encode('{"environmentId":"env","daemonInstanceId":"daemon"}')
    const controller = new AbortController()
    const relayPromise = channel.openRelayStream?.(params, controller.signal)
    if (relayPromise == null) throw new Error('relay stream API is unavailable')
    await vi.waitFor(() => expect(serverStreams).toHaveLength(1))
    expect(serverStreams[0]).toMatchObject({ type: 'relay', priority: 1 })
    expect(Array.from(serverStreams[0].params)).toEqual(Array.from(params))
    controller.abort()
    await expect(relayPromise).rejects.toThrow()
    channel.close()
    socket.peer.close()
  })

  it('opens events at priority 1 with empty params and sends/receives ordered length-prefixed JSON', async () => {
    const socket = new CarrierSocket()
    let serverStream: MuxIncomingStream | undefined
    socket.peer = new MuxSession({
      send(record) {
        socket.dispatch('message', { data: record.buffer.slice(record.byteOffset, record.byteOffset + record.byteLength) })
      },
      close: () => socket.close(),
    }, {
      profile: 'plaintext',
      initiator: false,
      onStream(stream) {
        serverStream = stream
        stream.accept()
      },
    })
    const onOpen = vi.fn()
    const onMessage = vi.fn()
    const connection = new ApplicationEventConnection({
      url: 'ws://test/ws/client',
      channelFactory: (url, handlers) => createApplicationEventMuxChannel(
        url,
        handlers,
        () => socket as unknown as WebSocket,
      ),
      onOpen,
      onMessage,
    })
    connection.connect()
    socket.open()
    await settle()
    expect(onOpen).toHaveBeenCalledOnce()
    expect(serverStream).toMatchObject({ type: 'events', params: new Uint8Array(), priority: 1 })

    const events = () => {
      if (serverStream == null) throw new Error('events stream was not opened')
      return serverStream
    }
    const clientMessage = { type: 'subscribe', resource: { kind: 'interactions' } } as const
    expect(connection.send(clientMessage)).toBe(true)
    await settle()
    const receivedFromClient = events()
    const read = receivedFromClient[Symbol.asyncIterator]().next()
    expect(await read).toEqual({ value: eventPayload(clientMessage), done: false })

    const response = { type: 'connected', eventNodeId: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', connectionId: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', heartbeatIntervalMillis: '1000' }
    const event = { type: 'heartbeat' }
    const framed = new Uint8Array([...eventPayload(response), ...eventPayload(event)])
    await events().write(framed.subarray(0, 2))
    await events().write(framed.subarray(2, 11))
    await events().write(framed.subarray(11))
    await settle()
    expect(onMessage.mock.calls.map(([message]) => message.type)).toEqual(['connected', 'heartbeat'])
    expect(connection.getStatus()).toBe('ready')

    const largeDetail = 'x'.repeat(2 * 1024 * 1024 + 17)
    const largeEvent = {
      type: 'event',
      resource: { kind: 'thread', id: '11111111-2222-4333-8444-555555555555' },
      name: 'realtime',
      data: { detail: largeDetail },
    }
    const largePayload = eventPayload(largeEvent)
    expect(largePayload.byteLength).toBeGreaterThan(2 * 1024 * 1024)
    await events().write(largePayload)
    await vi.waitFor(() => expect(onMessage.mock.calls.at(-1)?.[0]).toEqual(largeEvent))
    connection.disconnect()
    socket.peer.close()
  })

  it.each(['count', 'bytes'])('bounds pending %s including the in-flight write', async (budget) => {
    const socket = new CarrierSocket()
    socket.peer = new MuxSession({
      send(record) { socket.dispatch('message', { data: Uint8Array.from(record).buffer }) },
      close: () => socket.close(),
    }, {
      profile: 'plaintext', initiator: false,
      onStream(stream) { stream.accept() }, // Never grant more credit by reading.
    })
    const handlers = { onOpen: vi.fn(), onMessage: vi.fn(), onClose: vi.fn(), onProtocolError: vi.fn() }
    const channel = createApplicationEventMuxChannel('ws://test/ws/client', handlers, () => socket as unknown as WebSocket)
    try {
      socket.open()
      await vi.waitFor(() => expect(handlers.onOpen).toHaveBeenCalledOnce())
      const message = { type: 'subscribe', resource: { kind: 'environments' }, afterEntryId: '' } as const
      if (budget === 'count') {
        for (let i = 0; i < 512; i++) expect(channel.send(message)).toBe(true)
      } else {
        const frameLength = (text: string) => new TextEncoder().encode(JSON.stringify({ ...message, afterEntryId: text })).byteLength + 4
        const fillBytes = 2 * 1024 * 1024 - frameLength('')
        const chinese = '中'.repeat(Math.floor(fillBytes / 3))
        const text = chinese + 'x'.repeat(fillBytes - new TextEncoder().encode(chinese).byteLength)
        expect(frameLength(text)).toBe(2 * 1024 * 1024)
        expect(frameLength(`${text}x`)).toBe(2 * 1024 * 1024 + 1)
        expect(channel.send({ ...message, afterEntryId: text })).toBe(true)
      }
      expect(channel.send(message)).toBe(false)
      expect(socket.readyState).toBe(3)
    } finally {
      channel.close()
      socket.peer.close()
    }
  })

  it.each([
    ['oversized declaration', Uint8Array.of(1, 0, 0, 1), false],
    ['zero length', new Uint8Array(4), false],
    ['invalid UTF-8', Uint8Array.of(0, 0, 0, 1, 255), false],
    ['invalid JSON', Uint8Array.of(0, 0, 0, 1, 123), false],
    ['truncated header', Uint8Array.of(0, 0), true],
    ['truncated body', Uint8Array.of(0, 0, 0, 2, 123), true],
    ['manual close', Uint8Array.of(0, 0), false],
  ] as const)('distinguishes protocol failures from local shutdown: %s', async (reason, bytes, fin) => {
    const socket = new CarrierSocket()
    let events!: MuxIncomingStream
    socket.peer = new MuxSession({
      send(record) { socket.dispatch('message', { data: Uint8Array.from(record).buffer }) },
      close: () => socket.close(),
    }, {
      profile: 'plaintext', initiator: false,
      onStream(stream) { events = stream; stream.accept() },
    })
    const handlers = { onOpen: vi.fn(), onMessage: vi.fn(), onClose: vi.fn(), onProtocolError: vi.fn() }
    const channel = createApplicationEventMuxChannel('ws://test/ws/client', handlers, () => socket as unknown as WebSocket)
    try {
      socket.open()
      await settle()
      await events.write(bytes)
      await settle()
      if (fin) await events.closeWrite()
      if (reason === 'manual close') channel.close()
      await vi.waitFor(() => expect(handlers.onClose).toHaveBeenCalledOnce())
      expect(handlers.onProtocolError).toHaveBeenCalledTimes(reason === 'manual close' ? 0 : 1)
      expect(handlers.onMessage).not.toHaveBeenCalled()
    } finally {
      socket.peer.close()
    }
  })

  it('reconnects and restores subscriptions and resync after a stream-only backpressure reset', async () => {
    vi.useFakeTimers()
    const peers: { socket: CarrierSocket; stream?: MuxIncomingStream }[] = []
    const manager = new ApplicationEventManager({
      url: 'ws://test/ws/client',
      channelFactory: (url, handlers) => createApplicationEventMuxChannel(url, handlers, () => {
        const socket = new CarrierSocket()
        const peer: typeof peers[number] = { socket }
        peers.push(peer)
        socket.peer = new MuxSession({
          send(record) { socket.dispatch('message', { data: Uint8Array.from(record).buffer }) },
          close: () => socket.close(),
        }, {
          profile: 'plaintext',
          initiator: false,
          onStream(stream) { peer.stream = stream; stream.accept() },
        })
        return socket as unknown as WebSocket
      }),
    })
    const resource = { kind: 'interactions' } as const
    const onSubscribed = vi.fn()
    const onResync = vi.fn()
    manager.subscribe(resource, { onSubscribed, onResync })
    manager.connect()
    try {
      const subscribe = async (peer: typeof peers[number], connectionId: string) => {
        peer.socket.open()
        await settle()
        const stream = peer.stream
        if (stream == null) throw new Error('expected the browser to open events')
        // One subscription on each physical connection, including the new one after the reset.
        const request = await stream[Symbol.asyncIterator]().next()
        expect(request.value).toEqual(eventPayload({ type: 'subscribe', resource }))
        await stream.write(eventPayload({
          type: 'connected', eventNodeId: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
          connectionId, heartbeatIntervalMillis: '1000',
        }))
        await stream.write(eventPayload({ type: 'subscribed', resource, cursor: '0' }))
        return stream
      }
      const first = await subscribe(peers[0], 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb')
      await vi.waitFor(() => expect(onSubscribed).toHaveBeenCalledOnce())
      first.reset(ErrorCode.TIMEOUT, 'BACKPRESSURE')
      await vi.waitFor(() => expect(manager.getConnectionState().status).toBe('backoff'))
      await vi.advanceTimersByTimeAsync(300)
      expect(peers).toHaveLength(2)
      const second = await subscribe(peers[1], 'cccccccc-cccc-4ccc-8ccc-cccccccccccc')
      await second.write(eventPayload({ type: 'resync', resource }))
      await vi.waitFor(() => expect(onResync).toHaveBeenCalledOnce())
      expect(onSubscribed).toHaveBeenCalledTimes(2)
    } finally {
      manager.disconnect()
      for (const { socket } of peers) socket.peer.close()
    }
  })
})
