import { StrictMode } from 'react'
import { act, renderHook, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useIdeBrowserSession } from '@/features/environment/ide/ide-browser-session'
import type { IdeSessionLoadResult } from '@/features/environment/ide/ide-session-state'

const BROWSER_A = 'b1000000-0000-4000-8000-000000000001'
const CHANNEL_NAME = 'kk-studio:abc00000-0000-4000-8000-000000000001:kk-studio.ide-browser-session:u-1'

type Listener = (event: MessageEvent) => void

class TestBroadcastChannel {
  static channels = new Set<TestBroadcastChannel>()
  readonly listeners = new Set<Listener>()
  readonly name: string
  closed = false

  constructor(name: string) {
    this.name = name
    TestBroadcastChannel.channels.add(this)
  }

  addEventListener(type: string, listener: Listener): void {
    if (type === 'message') {
      this.listeners.add(listener)
    }
  }

  removeEventListener(type: string, listener: Listener): void {
    if (type === 'message') {
      this.listeners.delete(listener)
    }
  }

  postMessage(data: unknown): void {
    for (const channel of TestBroadcastChannel.channels) {
      if (channel !== this && channel.name === this.name && !channel.closed) {
        queueMicrotask(() => {
          for (const listener of channel.listeners) {
            listener({ data } as MessageEvent)
          }
        })
      }
    }
  }

  close(): void {
    this.closed = true
    TestBroadcastChannel.channels.delete(this)
  }
}

function initial(sessionSaved = true): IdeSessionLoadResult {
  return {
    browserSessionId: BROWSER_A,
    recoveryByView: {},
    recoveryError: false,
    sessionSaved,
  }
}

const originalBroadcastChannel = globalThis.BroadcastChannel
const originalLocks = Object.getOwnPropertyDescriptor(navigator, 'locks')

beforeEach(() => {
  TestBroadcastChannel.channels.clear()
  vi.stubGlobal('BroadcastChannel', TestBroadcastChannel)
  Reflect.deleteProperty(navigator, 'locks')
})

afterEach(() => {
  for (const channel of TestBroadcastChannel.channels) {
    channel.close()
  }
  vi.useRealTimers()
  vi.unstubAllGlobals()
  if (originalBroadcastChannel === undefined) {
    Reflect.deleteProperty(globalThis, 'BroadcastChannel')
  } else {
    vi.stubGlobal('BroadcastChannel', originalBroadcastChannel)
  }
  if (originalLocks == null) {
    Reflect.deleteProperty(navigator, 'locks')
  } else {
    Object.defineProperty(navigator, 'locks', originalLocks)
  }
})

describe('useIdeBrowserSession BroadcastChannel lifecycle', () => {
  it('runs without Web Locks and clones only after a matching live-document probe reply', async () => {
    const peer = new TestBroadcastChannel(CHANNEL_NAME)
    peer.addEventListener('message', ((event: MessageEvent<{ type: string; browserSessionId: string; documentId: string; probeId: string }>) => {
      const message = event.data
      if (message.type === 'probe') {
        peer.postMessage({ ...message, documentId: 'peer-document', type: 'ready' })
      }
    }) as Listener)
    const onClone = vi.fn()
    const onRestore = vi.fn()
    const onSuspend = vi.fn()
    const { result, unmount } = renderHook(
      () => useIdeBrowserSession({ userId: 'u-1', initial: initial(), onClone, onRestore, onSuspend }),
      { wrapper: StrictMode },
    )

    await waitFor(() => expect(result.current.status).toBe('cloned'))
    expect(navigator.locks).toBeUndefined()
    expect(result.current.browserSessionId).not.toBe(BROWSER_A)
    expect(onClone).toHaveBeenCalledWith(result.current.browserSessionId)
    expect(onRestore).not.toHaveBeenCalled()

    unmount()
    peer.close()
  })

  it('uses bounded fallback without a channel and suspends/restores across page lifecycle events', async () => {
    vi.stubGlobal('BroadcastChannel', undefined)
    const onClone = vi.fn()
    const onRestore = vi.fn()
    const onSuspend = vi.fn()
    const { result, unmount } = renderHook(() => useIdeBrowserSession({
      userId: 'u-1',
      initial: initial(false),
      onClone,
      onRestore,
      onSuspend,
    }))

    await waitFor(() => expect(result.current.status).toBe('ready'))
    expect(result.current.sessionSaved).toBe(false)
    expect(result.current.browserSessionId).toBe(BROWSER_A)
    expect(onRestore).toHaveBeenCalledTimes(1)

    act(() => window.dispatchEvent(new Event('pagehide')))
    expect(result.current.status).toBe('suspended')
    expect(onSuspend).toHaveBeenCalledTimes(1)

    act(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })))
    await waitFor(() => expect(result.current.status).toBe('ready'))
    expect(result.current.sessionSaved).toBe(false)
    expect(onRestore).toHaveBeenCalledTimes(2)
    expect(onClone).not.toHaveBeenCalled()

    unmount()
  })

  it('ignores replies for another probe and continues with the original identity after timeout', async () => {
    const peer = new TestBroadcastChannel(CHANNEL_NAME)
    const onClone = vi.fn()
    const { result, unmount } = renderHook(() => useIdeBrowserSession({
      userId: 'u-1',
      initial: initial(),
      onClone,
      onRestore: vi.fn(),
      onSuspend: vi.fn(),
    }))
    peer.addEventListener('message', ((event: MessageEvent<{ type: string; browserSessionId: string; documentId: string; probeId: string }>) => {
      const message = event.data
      if (message.type === 'probe') {
        peer.postMessage({ ...message, documentId: 'peer-document', probeId: 'unrelated-probe', type: 'ready' })
      }
    }) as Listener)

    await waitFor(() => expect(result.current.status).toBe('ready'), { timeout: 1000 })
    expect(result.current.browserSessionId).toBe(BROWSER_A)
    expect(onClone).not.toHaveBeenCalled()

    unmount()
    peer.close()
  })
})
