import { afterEach, expect, it, vi } from 'vitest'
import type { MuxStream } from '../../../platform/mux'
import { startIdeDataBridge, type IdeDataBinding } from './ide-data-bridge'

const token = 'aabbccdd-0123-4567-89ab-0123456789ab'
const request = {
  type: 'kk-studio.ide.connect', viewId: 'view', bindingEpoch: '1', reconnectionToken: token, reconnect: true,
}
const tick = () => new Promise<void>((resolve) => setTimeout(resolve, 0))
const data = (length = 1) => ({ type: 'data', bytes: new ArrayBuffer(length) })

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: Error) => void
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

// Synchronous delivery lets tests control peer ordering independently of Mux promises.
class Port extends EventTarget {
  readonly sent: unknown[] = []
  readonly start = vi.fn()
  readonly close = vi.fn()
  readonly postMessage = vi.fn((message: unknown, transfer: Transferable[] = []) => {
    expect(this.close).not.toHaveBeenCalled()
    this.sent.push(structuredClone(message, { transfer }))
  })

  receive(message: unknown) { this.dispatchEvent(new MessageEvent('message', { data: message })) }
  get transferable() { return this as unknown as MessagePort }
}

function upstream(chunks: Uint8Array[] = []) {
  const ack = deferred<Uint8Array>()
  const write = deferred<void>()
  const eof = deferred<void>()
  const read = vi.fn()
  const stream = {
    id: 1, type: 'ide-data', priority: 1, accepted: ack.promise,
    write: vi.fn(() => write.promise), closeWrite: vi.fn(async () => {}),
    reset: vi.fn(() => { eof.resolve(); ack.reject(new Error('reset')); write.reject(new Error('reset')) }),
    async *[Symbol.asyncIterator]() {
      for (const chunk of chunks) { read(); yield chunk }
      await eof.promise
    },
  } satisfies MuxStream
  // Production Mux observes optional events even when they have no waiter.
  void ack.promise.catch(() => {})
  void write.promise.catch(() => {})
  return { stream, ack, write, eof, read }
}

const cleanup: (() => void)[] = []
afterEach(() => cleanup.splice(0).reverse().forEach((stop) => stop()))

function setup(
  routes?: Parameters<typeof startIdeDataBridge>[3],
  isBoundFrame?: Parameters<typeof startIdeDataBridge>[4],
) {
  const iframe = document.createElement('iframe')
  document.body.append(iframe)
  cleanup.push(() => iframe.remove())
  const binding = Object.freeze({
    iframeWindow: iframe.contentWindow!, ideOrigin: 'https://ide.example:9443',
    environmentId: 'trusted-environment', viewId: 'view', bindingEpoch: '1',
  })
  let current: IdeDataBinding | undefined = binding
  const opening = deferred<MuxStream | Readonly<{ stream: MuxStream; route: 'Relay' | 'P2P' }>>()
  const open = vi.fn<Parameters<typeof startIdeDataBridge>[2]>(() => opening.promise)
  const stop = startIdeDataBridge(window, () => current, open, routes, isBoundFrame)
  cleanup.push(stop)
  function connect(overrides: Partial<MessageEventInit> = {}, port = new Port()) {
    const { ports = [port.transferable], ...init } = overrides
    const event = new MessageEvent('message', {
      data: request, source: binding.iframeWindow, origin: binding.ideOrigin, ...init,
    })
    // jsdom does not implement MessagePort and wraps synthetic ports as plain EventTargets.
    Object.defineProperty(event, 'ports', { value: ports })
    window.dispatchEvent(event)
    return port
  }
  return { binding, opening, open, stop, connect, rebind: (next?: IdeDataBinding) => { current = next } }
}

it('admits only the exact bound iframe, origin, view and epoch, with no destination override', () => {
  const { binding, connect, open, rebind } = setup()
  for (const overrides of [
    { source: window }, { origin: 'https://ide.example' }, { origin: 'null' },
    { data: { ...request, viewId: 'other' } }, { data: { ...request, bindingEpoch: '0' } },
    { data: { ...request, url: 'https://other.example' } }, { data: { ...request, environmentId: 'other' } },
    { data: { ...request, reconnect: 'true' } }, { data: { ...request, reconnectionToken: token.toUpperCase() } },
    { ports: [] }, { ports: [new Port().transferable, new Port().transferable] },
  ]) connect(overrides)
  rebind()
  connect()
  expect(open).not.toHaveBeenCalled()
  rebind(binding)
  const port = connect()
  connect({}, port)
  const duplicate = connect()
  expect(open).toHaveBeenCalledExactlyOnceWith(binding, { reconnectionToken: token, reconnect: true }, expect.any(AbortSignal))
  expect(open.mock.calls[0][0]).toBe(binding)
  expect(duplicate.close).toHaveBeenCalledOnce()
  expect(port.close).not.toHaveBeenCalled()
})

it('does not cancel the first route transition, then closes IDE data streams when the route switches', async () => {
  let route: 'Idle' | 'Connecting' | 'Relay' | 'P2P' = 'Idle'
  const listeners = new Set<() => void>()
  const routes = {
    getRoute: () => route,
    subscribe: (listener: () => void) => { listeners.add(listener); return () => { listeners.delete(listener) } },
  }
  const setRoute = (next: typeof route) => { route = next; for (const listener of listeners) listener() }
  const { connect, opening } = setup(routes)
  const { stream, ack } = upstream()
  const port = connect()
  setRoute('Connecting')
  setRoute('Relay')
  expect(stream.reset).not.toHaveBeenCalled()

  opening.resolve({ stream, route: 'Relay' })
  ack.resolve(new Uint8Array())
  await tick()
  expect(port.sent).toEqual([{ type: 'open' }])
  setRoute('P2P')
  expect(stream.reset).toHaveBeenCalledOnce()
  expect(port.sent).toEqual([{ type: 'open' }, { type: 'close' }])
})

it('waits for upstream ACK and applies independent, transferable one-chunk windows', async () => {
  const { connect, opening } = setup()
  const storage = new Uint8Array(65539).fill(42)
  const { stream, ack, write, read, eof } = upstream([storage.subarray(1, -1), Uint8Array.of(3)])
  const port = connect()
  opening.resolve(stream)
  await tick()
  expect(port.sent).toEqual([])

  ack.resolve(new Uint8Array())
  await tick()
  const first = new Uint8Array(65536).fill(42)
  expect(port.sent).toHaveLength(2)
  expect(port.sent[0]).toEqual({ type: 'open' })
  expect(port.sent[1]).toEqual({ type: 'data', bytes: first.buffer })
  expect(port.postMessage.mock.calls[1][1]).toHaveLength(1)
  expect((port.postMessage.mock.calls[1][1]![0] as ArrayBuffer).byteLength).toBe(0)
  expect(storage.byteLength).toBe(65539)
  expect(read).toHaveBeenCalledTimes(1)

  port.receive({ type: 'data', bytes: Uint8Array.of(7).buffer })
  expect(stream.write).toHaveBeenCalledExactlyOnceWith(Uint8Array.of(7))
  expect(port.sent).toHaveLength(2)
  write.resolve()
  await tick()
  expect(port.sent[2]).toEqual({ type: 'ack' })

  port.receive({ type: 'ack' })
  await tick()
  expect(port.sent[3]).toEqual({ type: 'data', bytes: Uint8Array.of(42).buffer })
  expect(read).toHaveBeenCalledTimes(1)
  port.receive({ type: 'ack' })
  await tick()
  expect(port.sent[4]).toEqual({ type: 'data', bytes: Uint8Array.of(3).buffer })
  port.receive({ type: 'ack' })
  eof.resolve()
  await tick()
  expect(port.sent[5]).toEqual({ type: 'close' })
  expect(port.close).toHaveBeenCalledOnce()
})

it.each([
  { type: 'ack' }, { type: 'unknown' }, { ...data(), extra: true }, data(0), data(65537),
])('closes on an invalid or unsolicited message ($type)', async (message) => {
  const { connect, opening } = setup()
  const { stream, ack } = upstream()
  const port = connect()
  opening.resolve(stream)
  ack.resolve(new Uint8Array())
  await tick()
  port.receive(message)
  expect(stream.write).not.toHaveBeenCalled()
  expect(stream.reset).toHaveBeenCalledOnce()
  expect(port.sent).toEqual([{ type: 'open' }, { type: 'close' }])
})

it('never queues a second inbound DATA or acknowledges after close', async () => {
  const { connect, opening } = setup()
  const { stream, ack, write } = upstream([Uint8Array.of(5), Uint8Array.of(6)])
  const port = connect()
  opening.resolve(stream)
  ack.resolve(new Uint8Array())
  await tick()
  port.receive(data())
  port.receive(data())
  write.resolve()
  await tick()
  expect(stream.write).toHaveBeenCalledOnce()
  expect(stream.reset).toHaveBeenCalledOnce()
  expect(port.sent).toEqual([{ type: 'open' }, { type: 'data', bytes: Uint8Array.of(5).buffer }, { type: 'close' }])
})

it.each(['peer close', 'unmount', 'pagehide', 'epoch switch', 'early data', 'upstream failure'])(
  'never opens after %s during attach', async (reason) => {
    const { binding, connect, open, opening, rebind, stop } = setup()
    const { stream } = upstream()
    const port = connect()
    if (reason === 'peer close') port.receive({ type: 'close' })
    if (reason === 'unmount') { stop(); connect() }
    if (reason === 'pagehide') window.dispatchEvent(new Event('pagehide'))
    if (reason === 'epoch switch') rebind({ ...binding, bindingEpoch: '2' })
    if (reason === 'early data') port.receive(data())
    if (reason === 'upstream failure') opening.reject(new Error('attach failed'))
    else opening.resolve(stream)
    await tick()
    expect(open).toHaveBeenCalledOnce()
    expect(open.mock.calls[0][2].aborted).toBe(true)
    expect(stream.reset).toHaveBeenCalledTimes(reason === 'upstream failure' ? 0 : 1)
    expect(port.sent).toEqual(reason === 'peer close' ? [] : [{ type: 'error' }])
    expect(port.close).toHaveBeenCalledOnce()
  },
)

it('releases an old epoch even while waiting on port credit and allows a reconnect under the new binding', async () => {
  const { binding, connect, open, opening, rebind } = setup()
  const { stream, ack } = upstream([Uint8Array.of(5), Uint8Array.of(6)])
  const port = connect()
  opening.resolve(stream)
  ack.resolve(new Uint8Array())
  await tick()
  const next = { ...binding, bindingEpoch: '2' }
  rebind(next)
  const newOpening = deferred<MuxStream>()
  open.mockReturnValueOnce(newOpening.promise)
  connect({ data: { ...request, bindingEpoch: '2' } })
  port.receive({ type: 'ack' })
  await tick()
  expect(open.mock.calls[1][0]).toBe(next)
  expect(open.mock.calls[0][2].aborted).toBe(true)
  expect(stream.reset).toHaveBeenCalledOnce()
  expect(port.sent).toEqual([{ type: 'open' }, { type: 'data', bytes: Uint8Array.of(5).buffer }, { type: 'close' }])
})

// 意图：当绑定暂时不可用（例如对账中）时，对已验证的 bound iframe 立即回 error 并关口，避免 15s 超时；伪造源仍静默丢弃。
it('fast-fails bound-iframe connects when authorization is unavailable without signaling spoofed origins', () => {
  let boundWindow: Window | null = null
  const { binding, connect, open, rebind } = setup(
    undefined,
    (source, origin) => source === boundWindow && origin === 'https://ide.example:9443',
  )
  boundWindow = binding.iframeWindow
  rebind()

  const spoofedOriginPort = connect({ origin: 'https://evil.example' })
  const spoofedSourcePort = connect({ source: window })
  expect(spoofedOriginPort.sent).toEqual([])
  expect(spoofedOriginPort.close).not.toHaveBeenCalled()
  expect(spoofedSourcePort.sent).toEqual([])
  expect(spoofedSourcePort.close).not.toHaveBeenCalled()

  const boundPort = connect()
  expect(open).not.toHaveBeenCalled()
  expect(boundPort.sent).toEqual([{ type: 'error' }])
  expect(boundPort.close).toHaveBeenCalledOnce()
})
