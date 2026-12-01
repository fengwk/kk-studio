import { StrictMode } from 'react'
import { act, renderHook, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { useIdeBrowserSession } from '@/features/environment/ide/ide-browser-session'
import type { IdeSessionLoadResult } from '@/features/environment/ide/ide-session-state'

const BROWSER_A = 'b1000000-0000-4000-8000-000000000001'

interface DeferredLockRequest {
  name: string
  options: LockOptions
  callback: (lock: Lock | null) => Promise<unknown>
  resolve: () => void
  reject: (reason?: unknown) => void
}

function deferredLocks() {
  const calls: DeferredLockRequest[] = []
  const request = vi.fn((
    name: string,
    options: LockOptions,
    callback: (lock: Lock | null) => Promise<unknown>,
  ) => new Promise<void>((resolve, reject) => {
    calls.push({ name, options, callback, resolve, reject })
  }))
  return {
    calls,
    request,
    manager: { request } as unknown as LockManager,
  }
}

function installLocks(manager: LockManager): void {
  Object.defineProperty(navigator, 'locks', {
    configurable: true,
    value: manager,
  })
}

function availableLock(call: DeferredLockRequest): Lock {
  return { name: call.name } as Lock
}

function initial(sessionSaved = true): IdeSessionLoadResult {
  return {
    browserSessionId: BROWSER_A,
    recoveryByView: {},
    recoveryError: false,
    sessionSaved,
  }
}

const originalLocks = Object.getOwnPropertyDescriptor(navigator, 'locks')

afterEach(() => {
  if (originalLocks == null) {
    Reflect.deleteProperty(navigator, 'locks')
  } else {
    Object.defineProperty(navigator, 'locks', originalLocks)
  }
})

describe('useIdeBrowserSession locks', () => {
  it('does not leak a lock released before the async native callback and serializes StrictMode remount', async () => {
    const locks = deferredLocks()
    installLocks(locks.manager)
    const onClone = vi.fn()
    const onRestore = vi.fn()
    const onSuspend = vi.fn()
    const { result, unmount } = renderHook(
      () => useIdeBrowserSession({ userId: 'u-1', initial: initial(), onClone, onRestore, onSuspend }),
      { wrapper: StrictMode },
    )

    await waitFor(() => expect(locks.calls).toHaveLength(1))
    expect(locks.request).toHaveBeenCalledTimes(1)
    expect(result.current.status).toBe('acquiring')

    const firstCallback = locks.calls[0]!.callback(availableLock(locks.calls[0]!))
    await firstCallback
    locks.calls[0]!.resolve()

    await waitFor(() => expect(locks.calls).toHaveLength(2))
    const secondCallback = locks.calls[1]!.callback(availableLock(locks.calls[1]!))
    locks.calls[1]!.resolve()

    await waitFor(() => expect(result.current.status).toBe('ready'))
    expect(result.current.browserSessionId).toBe(BROWSER_A)
    expect(onClone).not.toHaveBeenCalled()
    expect(onRestore).toHaveBeenCalled()

    unmount()
    await secondCallback
  })

  it('preserves the real sessionSaved flag across pagehide/pageshow', async () => {
    const locks = deferredLocks()
    installLocks(locks.manager)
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

    await waitFor(() => expect(locks.calls).toHaveLength(1))
    const firstCallback = locks.calls[0]!.callback(availableLock(locks.calls[0]!))
    await waitFor(() => expect(result.current.status).toBe('ready'))
    expect(result.current.sessionSaved).toBe(false)

    act(() => {
      window.dispatchEvent(new Event('pagehide'))
    })
    expect(result.current.status).toBe('suspended')
    await firstCallback
    locks.calls[0]!.resolve()

    act(() => {
      window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }))
    })
    await waitFor(() => expect(locks.calls).toHaveLength(2))
    const secondCallback = locks.calls[1]!.callback(availableLock(locks.calls[1]!))
    locks.calls[1]!.resolve()

    await waitFor(() => expect(result.current.status).toBe('ready'))
    expect(result.current.sessionSaved).toBe(false)
    expect(onSuspend).toHaveBeenCalled()
    expect(onRestore).toHaveBeenCalled()
    expect(onClone).not.toHaveBeenCalled()

    unmount()
    await secondCallback
  })

  // 意图：验证同文档内不同 hook 实例先后卸载与挂载时，后者等待前者释放锁回调退出而不误判为复制标签页；
  //       同时确认锁未被释放时（跨标签页并发），仍立即识别占用并派生克隆会话。
  it('serializes same-document lock handoff across separate hook remounts while preserving clone detection', async () => {
    const heldNames = new Set<string>()
    let releaseFirstCallback!: () => void
    const firstLockExited = new Promise<void>((resolve) => {
      releaseFirstCallback = resolve
    })
    const request = vi.fn(async (
      name: string,
      _options: LockOptions,
      callback: (lock: Lock | null) => Promise<unknown>,
    ) => {
      if (heldNames.has(name)) {
        await callback(null)
        return
      }
      heldNames.add(name)
      try {
        await callback({ name } as Lock)
        if (request.mock.calls.length === 1) {
          await firstLockExited
        }
      } finally {
        heldNames.delete(name)
      }
    })
    installLocks({ request } as unknown as LockManager)

    const onClone1 = vi.fn()
    const onRestore1 = vi.fn()
    const first = renderHook(() => useIdeBrowserSession({
      userId: 'u-1',
      initial: initial(),
      onClone: onClone1,
      onRestore: onRestore1,
      onSuspend: vi.fn(),
    }))
    await waitFor(() => expect(first.result.current.status).toBe('ready'))

    // 卸载第一个实例：release() 触发但锁回调仍阻塞在 firstLockExited；同文档第二个实例立即挂载。
    first.unmount()
    const onClone2 = vi.fn()
    const onRestore2 = vi.fn()
    const second = renderHook(() => useIdeBrowserSession({
      userId: 'u-1',
      initial: initial(),
      onClone: onClone2,
      onRestore: onRestore2,
      onSuspend: vi.fn(),
    }))
    await Promise.resolve()
    expect(request).toHaveBeenCalledTimes(1)

    releaseFirstCallback()
    await waitFor(() => expect(second.result.current.status).toBe('ready'))
    expect(second.result.current.browserSessionId).toBe(BROWSER_A)
    expect(onClone2).not.toHaveBeenCalled()
    expect(onRestore2).toHaveBeenCalledTimes(1)

    // 当同文档尚未释放该锁时（模拟另一活标签页持有锁），新实例立即判为 cloned。
    const onCloneOtherTab = vi.fn()
    const otherTab = renderHook(() => useIdeBrowserSession({
      userId: 'u-1',
      initial: initial(),
      onClone: onCloneOtherTab,
      onRestore: vi.fn(),
      onSuspend: vi.fn(),
    }))
    await waitFor(() => expect(otherTab.result.current.status).toBe('cloned'))
    expect(otherTab.result.current.browserSessionId).not.toBe(BROWSER_A)
    expect(onCloneOtherTab).toHaveBeenCalledTimes(1)

    otherTab.unmount()
    second.unmount()
  })
})
