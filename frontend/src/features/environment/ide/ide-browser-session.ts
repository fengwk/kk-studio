import { useCallback, useEffect, useRef, useState } from 'react'
import { createUuid } from '@/shared/lib/uuid'
import {
  saveIdeSession,
  type IdeSessionLoadResult,
  type IdeSessionStorage,
} from '@/features/environment/ide/ide-session-state'

export type IdeBrowserSessionStatus =
  | 'acquiring'
  | 'ready'
  | 'cloned'
  | 'suspended'
  | 'conflict'
  | 'unsupported'
  | 'unavailable'

export interface IdeBrowserSessionState {
  browserSessionId: string
  status: IdeBrowserSessionStatus
  /** 克隆 tab 的新身份是否成功写入 sessionStorage。 */
  sessionSaved: boolean
}

/**
 * 会话已取得身份（`ready` 或复制 tab 后拿到的独立 `cloned`）时，才允许发出需要会话身份的请求。
 * `acquiring`/`suspended`/`conflict`/`unsupported`/`unavailable` 都不是可运行状态。
 */
export function isIdeBrowserSessionReady(status: IdeBrowserSessionStatus): boolean {
  return status === 'ready' || status === 'cloned'
}

interface BrowserSessionLock {
  acquired: Promise<boolean>
  release: () => void
  /** native request callback 退出后完成；同一文档的下一次 acquire 必须排在其后。 */
  completed: Promise<void>
}

/**
 * 同文档内正在退出的锁回调（由 release() 登记，callback 完全退出并释放原生 Web Lock 后清除）。
 * 不同标签页各自拥有独立运行时与空表，因此复制 tab 仍立即看到原标签页持有的锁。
 */
const pendingDocumentReleases = new Map<string, Promise<void>>()

/**
 * 对 browserSessionId 做同源独占。Web Locks 不可用或无法取得锁时显式报告，
 * 不退回共享身份、心跳或本地时间接管。
 *
 * <p>release 可能早于 native request callback。已释放标记会让迟到 callback 立即返回，
 * completed 与同文档释放排队保证同一文档的连续挂载不会排在尚未退出的释放请求之前。
 */
function acquireBrowserSessionLock(
  browserSessionId: string,
  after?: Promise<void>,
): BrowserSessionLock {
  const locks = navigator.locks
  if (locks == null) {
    return {
      acquired: Promise.resolve(false),
      release: () => {},
      completed: Promise.resolve(),
    }
  }
  let released = false
  let completedSettled = false
  let resolveAcquired: (acquired: boolean) => void = () => {}
  const acquired = new Promise<boolean>((resolve) => {
    resolveAcquired = resolve
  })
  let resolveRelease: () => void = () => {}
  const releaseSignal = new Promise<void>((resolve) => {
    resolveRelease = resolve
  })
  let resolveCompleted: () => void = () => {}
  const completed = new Promise<void>((resolve) => {
    resolveCompleted = resolve
  })
  const name = `kk-studio.ide-session:${browserSessionId}`
  void (async () => {
    try {
      if (after != null) {
        await after
      }
      while (!released) {
        const pendingRelease = pendingDocumentReleases.get(browserSessionId)
        if (pendingRelease == null || pendingRelease === completed) {
          break
        }
        await pendingRelease
      }
      if (released) {
        return
      }
      await locks.request(name, { ifAvailable: true }, async (lock) => {
        if (lock == null || released) {
          resolveAcquired(false)
          return
        }
        resolveAcquired(true)
        await releaseSignal
      })
    } catch {
      resolveAcquired(false)
    } finally {
      completedSettled = true
      if (pendingDocumentReleases.get(browserSessionId) === completed) {
        pendingDocumentReleases.delete(browserSessionId)
      }
      resolveCompleted()
    }
  })()
  return {
    acquired,
    release: () => {
      if (released) {
        return
      }
      released = true
      if (!completedSettled) {
        pendingDocumentReleases.set(browserSessionId, completed)
      }
      resolveAcquired(false)
      resolveRelease()
    },
    completed,
  }
}

interface UseIdeBrowserSessionOptions {
  userId: string
  initial: IdeSessionLoadResult
  storage?: IdeSessionStorage
  /** 克隆 tab 丢弃复制来的运行身份；只保留展示偏好。 */
  onClone: (browserSessionId: string) => void
  /** 正常页面恢复（含 BFCache）后重新确认权威绑定。 */
  onRestore: () => void
  /** pagehide 立即撤回使用证明，不作为服务端恢复正确性的前提。 */
  onSuspend: () => void
}

/**
 * 一个浏览器 tab 的 Chat IDE 会话身份。
 *
 * <p>刷新复用 sessionStorage 中的 browserSessionId；复制 tab 若发现同一会话已被
 * 活页面持有，就生成新会话并清空复制来的运行身份。锁是会话互斥，不是网络在线判据。
 */
export function useIdeBrowserSession({
  userId,
  initial,
  storage,
  onClone,
  onRestore,
  onSuspend,
}: UseIdeBrowserSessionOptions): IdeBrowserSessionState {
  const [state, setState] = useState<IdeBrowserSessionState>(() => ({
    browserSessionId: initial.browserSessionId,
    status: 'acquiring',
    sessionSaved: initial.sessionSaved,
  }))
  const currentLockRef = useRef<BrowserSessionLock | null>(null)
  const generationRef = useRef(0)
  const callbacksRef = useRef({ onClone, onRestore, onSuspend })
  const userIdRef = useRef(userId)
  const initialRef = useRef(initial)
  const storageRef = useRef(storage)
  const mountedRef = useRef(false)
  const sessionRef = useRef(initial.browserSessionId)
  const sessionSavedRef = useRef(initial.sessionSaved)

  useEffect(() => {
    callbacksRef.current = { onClone, onRestore, onSuspend }
    userIdRef.current = userId
    initialRef.current = initial
    storageRef.current = storage
  })

  const acquire = useCallback((browserSessionId: string, clone: boolean, sessionSaved = true) => {
    const start = (candidateId: string, candidateClone: boolean, candidateSaved: boolean) => {
      const generation = generationRef.current + 1
      generationRef.current = generation
      const previous = currentLockRef.current
      previous?.release()
      const lock = acquireBrowserSessionLock(candidateId, previous?.completed)
      currentLockRef.current = lock
      void lock.acquired.then((acquired) => {
        if (!mountedRef.current || generationRef.current !== generation) {
          lock.release()
          return
        }
        if (!acquired) {
          if (candidateClone) {
            sessionSavedRef.current = candidateSaved
            setState({
              browserSessionId: candidateId,
              status: 'unavailable',
              sessionSaved: candidateSaved,
            })
            return
          }
          // 复制 tab 继承同一 sessionStorage；原页面仍持有锁时生成独立会话。
          const clonedId = createUuid()
          const saved = saveIdeSession(
            userIdRef.current,
            clonedId,
            {},
            storageRef.current,
          )
          start(clonedId, true, saved)
          return
        }
        sessionRef.current = candidateId
        sessionSavedRef.current = candidateSaved
        setState({
          browserSessionId: candidateId,
          status: candidateClone ? 'cloned' : 'ready',
          sessionSaved: candidateSaved,
        })
        if (candidateClone) {
          callbacksRef.current.onClone(candidateId)
        } else {
          callbacksRef.current.onRestore()
        }
      })
    }
    start(browserSessionId, clone, sessionSaved)
  }, [])

  useEffect(() => {
    mountedRef.current = true
    if (navigator.locks == null) {
      sessionSavedRef.current = false
      setState({
        browserSessionId: sessionRef.current,
        status: 'unsupported',
        sessionSaved: false,
      })
    } else {
      acquire(sessionRef.current, false, sessionSavedRef.current)
    }
    return () => {
      mountedRef.current = false
      generationRef.current += 1
      currentLockRef.current?.release()
    }
  }, [acquire])

  useEffect(() => {
    const handlePageHide = () => {
      callbacksRef.current.onSuspend()
      const generation = generationRef.current + 1
      generationRef.current = generation
      currentLockRef.current?.release()
      if (mountedRef.current) {
        setState((current) => ({ ...current, status: 'suspended' }))
      }
    }
    const handlePageShow = (event: PageTransitionEvent) => {
      if (!event.persisted) {
        return
      }
      if (navigator.locks == null) {
        setState((current) => ({ ...current, status: 'unsupported' }))
        return
      }
      const browserSessionId = sessionRef.current
      const generation = generationRef.current + 1
      generationRef.current = generation
      const previous = currentLockRef.current
      previous?.release()
      const lock = acquireBrowserSessionLock(browserSessionId, previous?.completed)
      currentLockRef.current = lock
      void lock.acquired.then((acquired) => {
        if (!mountedRef.current || generationRef.current !== generation) {
          lock.release()
          return
        }
        const sessionSaved = sessionSavedRef.current
        if (!acquired) {
          setState({ browserSessionId, status: 'conflict', sessionSaved })
          return
        }
        setState({ browserSessionId, status: 'ready', sessionSaved })
        callbacksRef.current.onRestore()
      })
    }
    window.addEventListener('pagehide', handlePageHide)
    window.addEventListener('pageshow', handlePageShow)
    return () => {
      window.removeEventListener('pagehide', handlePageHide)
      window.removeEventListener('pageshow', handlePageShow)
    }
  }, [])

  return state
}
