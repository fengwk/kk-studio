import { useEffect, useLayoutEffect, useRef, type RefObject } from 'react'
import { ApiError } from '@/shared/api/client'
import {
  probeIdeViewSession,
  renewIdeViewSession,
  type IdeSessionTimeDTO,
} from '@/features/environment/ide/environment-ide-service'
import { validateIdeSessionTime } from '@/features/environment/ide/ide-contract'
import { ideSessionUrl, validateIdeEntryUrl } from '@/features/environment/ide/ide-url'
import type { IdeViewState } from '@/features/environment/ide/ide-view-state'

export const SESSION_RENEWAL_LEAD_MS = 5 * 60 * 1000
export const SESSION_PROBE_INTERVAL_MS = 10 * 1000
export const MIN_SHORT_TTL_RENEWAL_DELAY_MS = 1000

/**
 * 基于服务端 `expiresAt - serverTime` 计算下一次续期延时（绝不依赖本机墙钟）。
 * 返回 `null` 表示会话已过期，不得再发送续期请求。
 */
export function computeSessionRenewalDelayMs(
  time: IdeSessionTimeDTO,
  mode: 'probe' | 'renew',
): number | null {
  const remainingMs = time.expiresAt - time.serverTime
  if (!Number.isFinite(remainingMs) || remainingMs <= 0) {
    return null
  }
  if (remainingMs > SESSION_RENEWAL_LEAD_MS) {
    return remainingMs - SESSION_RENEWAL_LEAD_MS
  }
  if (mode === 'probe') {
    return 0
  }
  return Math.max(MIN_SHORT_TTL_RENEWAL_DELAY_MS, Math.floor(remainingMs / 2))
}

interface UseIdeSessionRenewalOptions {
  viewsRef: RefObject<Record<string, IdeViewState>>
  mountedRef: RefObject<boolean>
  sessionReady: () => boolean
  updateView: (
    viewId: string,
    attempt: number,
    patch: Partial<IdeViewState>,
  ) => IdeViewState | null
  onBindingConflict: (viewId: string) => void
  onProbeFailureOrStopped?: (viewId: string) => void
  onAuthorizationRevoked?: (viewId: string) => void
}

/**
 * 单视图窗口 Cookie 探测与静默续期管理：
 * - T3 加载完成后及可见页面中每 10 秒用 GET `__ide/session` 探测，按 `expiresAt - serverTime` 在到期前约 5 分钟安排 POST 续期；
 * - 页面恢复（visibilitychange / pageshow / BFCache）时重算有效期；
 * - 401 停止续期并提示重新认证/进入；409 转入绑定恢复；503 保留状态并等待 environments 恢复事件；超时不循环重试。
 */
export function useIdeSessionRenewal({
  viewsRef,
  mountedRef,
  sessionReady,
  updateView,
  onBindingConflict,
  onProbeFailureOrStopped,
  onAuthorizationRevoked,
}: UseIdeSessionRenewalOptions) {
  const timersRef = useRef(new Map<string, ReturnType<typeof setTimeout>>())
  const tokensRef = useRef(new Map<string, number>())
  const pending503Ref = useRef(new Map<string, 'probe' | 'renew'>())
  const wasHiddenRef = useRef(false)
  const latestRef = useRef({
    sessionReady,
    updateView,
    onBindingConflict,
    onProbeFailureOrStopped,
    onAuthorizationRevoked,
  })
  useLayoutEffect(() => {
    latestRef.current = {
      sessionReady,
      updateView,
      onBindingConflict,
      onProbeFailureOrStopped,
      onAuthorizationRevoked,
    }
  })

  function nextToken(viewId: string): number {
    const token = (tokensRef.current.get(viewId) ?? 0) + 1
    tokensRef.current.set(viewId, token)
    return token
  }

  function clearViewSessionTimer(viewId: string): void {
    const existing = timersRef.current.get(viewId)
    if (existing !== undefined) {
      clearTimeout(existing)
      timersRef.current.delete(viewId)
    }
    pending503Ref.current.delete(viewId)
    nextToken(viewId)
  }

  function clearAllSessionTimers(): void {
    for (const timer of timersRef.current.values()) {
      clearTimeout(timer)
    }
    timersRef.current.clear()
    pending503Ref.current.clear()
    for (const viewId of [...tokensRef.current.keys()]) {
      nextToken(viewId)
    }
  }

  async function runSessionRequest(
    viewId: string,
    mode: 'probe' | 'renew',
  ): Promise<void> {
    const view = viewsRef.current[viewId]
    if (
      view == null
      || view.status !== 'ready'
      || view.entryUrl == null
      || view.bindingEpoch == null
      || view.closeInFlight
    ) {
      return
    }
    const existingTimer = timersRef.current.get(viewId)
    if (existingTimer !== undefined) {
      clearTimeout(existingTimer)
      timersRef.current.delete(viewId)
    }
    const token = nextToken(viewId)
    const { attempt, bindingEpoch, entryUrl, environmentId } = view

    try {
      const sessionUrl = ideSessionUrl(validateIdeEntryUrl(entryUrl, environmentId, viewId))
      const raw = mode === 'probe'
        ? await probeIdeViewSession(sessionUrl)
        : await renewIdeViewSession(sessionUrl)
      if (!mountedRef.current || tokensRef.current.get(viewId) !== token) {
        return
      }
      const current = viewsRef.current[viewId]
      if (
        current == null
        || current.attempt !== attempt
        || current.status !== 'ready'
        || current.bindingEpoch !== bindingEpoch
        || current.entryUrl !== entryUrl
        || current.closeInFlight
      ) {
        return
      }
      const time = validateIdeSessionTime(raw)
      const delayMs = computeSessionRenewalDelayMs(time, mode)
      pending503Ref.current.delete(viewId)
      if (delayMs == null) {
        latestRef.current.updateView(viewId, attempt, {
          cookieStatus: 'expired',
          sessionExpiresAt: null,
        })
        latestRef.current.onProbeFailureOrStopped?.(viewId)
        return
      }
      latestRef.current.updateView(viewId, attempt, {
        cookieStatus: 'active',
        sessionExpiresAt: time.expiresAt,
      })
      if (!current.iframeLoaded || document.visibilityState !== 'visible') {
        return
      }
      const remainingMs = time.expiresAt - time.serverTime
      const nextMode: 'probe' | 'renew' =
        remainingMs <= SESSION_RENEWAL_LEAD_MS ? 'renew' : 'probe'
      const timeoutDelay =
        nextMode === 'renew' ? delayMs : Math.min(SESSION_PROBE_INTERVAL_MS, delayMs)
      const timer = setTimeout(() => {
        timersRef.current.delete(viewId)
        if (document.visibilityState === 'visible') {
          void runSessionRequest(viewId, nextMode)
        }
      }, timeoutDelay)
      timersRef.current.set(viewId, timer)
    } catch (error) {
      if (!mountedRef.current || tokensRef.current.get(viewId) !== token) {
        return
      }
      const current = viewsRef.current[viewId]
      if (
        current == null
        || current.attempt !== attempt
        || current.status !== 'ready'
        || current.bindingEpoch !== bindingEpoch
        || current.entryUrl !== entryUrl
        || current.closeInFlight
      ) {
        return
      }
      if (error instanceof ApiError) {
        if (error.status === 403 && error.reason === 'CHAT_SPACE_ACCESS_REVOKED') {
          pending503Ref.current.delete(viewId)
          latestRef.current.onAuthorizationRevoked?.(viewId)
          latestRef.current.onProbeFailureOrStopped?.(viewId)
          return
        }
        if (error.status === 401) {
          pending503Ref.current.delete(viewId)
          latestRef.current.updateView(viewId, attempt, {
            cookieStatus: 'expired',
            sessionExpiresAt: null,
          })
          latestRef.current.onProbeFailureOrStopped?.(viewId)
          return
        }
        if (error.status === 409) {
          pending503Ref.current.delete(viewId)
          latestRef.current.updateView(viewId, attempt, {
            cookieStatus: 'idle',
          })
          latestRef.current.onBindingConflict(viewId)
          return
        }
        if (error.status === 503) {
          pending503Ref.current.set(viewId, mode)
          latestRef.current.updateView(viewId, attempt, {
            cookieStatus: 'unavailable',
          })
          latestRef.current.onProbeFailureOrStopped?.(viewId)
          return
        }
      }
      pending503Ref.current.delete(viewId)
      latestRef.current.updateView(viewId, attempt, {
        cookieStatus: 'probe-error',
        sessionExpiresAt: null,
      })
      latestRef.current.onProbeFailureOrStopped?.(viewId)
    }
  }

  function probeViewSession(viewId: string): void {
    void runSessionRequest(viewId, 'probe')
  }

  function reprobeActiveViews(): void {
    if (!latestRef.current.sessionReady()) {
      return
    }
    for (const view of Object.values(viewsRef.current)) {
      if (
        view.status === 'ready'
        && view.entryUrl != null
        && view.iframeLoaded
        && !view.closeInFlight
        && view.cookieStatus !== 'expired'
        && view.cookieStatus !== 'unavailable'
      ) {
        probeViewSession(view.viewId)
      }
    }
  }

  function retryUnavailableViewsForEnvironment(environmentId: string): void {
    for (const view of Object.values(viewsRef.current)) {
      if (
        view.environmentId === environmentId
        && view.status === 'ready'
        && view.entryUrl != null
        && !view.closeInFlight
        && view.cookieStatus === 'unavailable'
      ) {
        const mode = pending503Ref.current.get(view.viewId) ?? 'probe'
        void runSessionRequest(view.viewId, mode)
      }
    }
  }

  useEffect(() => {
    wasHiddenRef.current = document.visibilityState === 'hidden'
    const handleVisibilityChange = () => {
      if (document.visibilityState === 'hidden') {
        wasHiddenRef.current = true
        return
      }
      if (document.visibilityState === 'visible' && wasHiddenRef.current) {
        wasHiddenRef.current = false
        reprobeActiveViews()
      }
    }
    const handlePageShow = (event: PageTransitionEvent) => {
      if (event.persisted) {
        wasHiddenRef.current = false
        reprobeActiveViews()
      }
    }
    document.addEventListener('visibilitychange', handleVisibilityChange)
    window.addEventListener('pageshow', handlePageShow)
    return () => {
      document.removeEventListener('visibilitychange', handleVisibilityChange)
      window.removeEventListener('pageshow', handlePageShow)
      clearAllSessionTimers()
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps -- 挂载期间固定清理文档监听器与定时器
  }, [])

  return {
    probeViewSession,
    reprobeActiveViews,
    retryUnavailableViewsForEnvironment,
    clearViewSessionTimer,
    clearAllSessionTimers,
  }
}
