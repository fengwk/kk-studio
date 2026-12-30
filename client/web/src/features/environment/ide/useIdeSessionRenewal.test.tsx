import { useRef } from 'react'
import { act, renderHook } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '@/shared/api/client'
import * as ideService from '@/features/environment/ide/environment-ide-service'
import type { IdeViewState } from '@/features/environment/ide/ide-view-state'
import {
  computeSessionRenewalDelayMs,
  MIN_SHORT_TTL_RENEWAL_DELAY_MS,
  SESSION_PROBE_INTERVAL_MS,
  SESSION_RENEWAL_LEAD_MS,
  useIdeSessionRenewal,
} from '@/features/environment/ide/useIdeSessionRenewal'

vi.mock('@/features/environment/ide/environment-ide-service', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/features/environment/ide/environment-ide-service')>()
  return {
    ...actual,
    probeIdeViewSession: vi.fn(),
    renewIdeViewSession: vi.fn(),
  }
})

const probeMock = vi.mocked(ideService.probeIdeViewSession)
const renewMock = vi.mocked(ideService.renewIdeViewSession)

const ENV = '2701131776000000001'
const VIEW = 'c1000000-0000-4000-8000-000000000001'
const DAEMON = 'd1000000-0000-4000-8000-000000000001'
const CLAIM = 'e1000000-0000-4000-8000-000000000001'
const CHAT_SPACE = '2852126720000000001'
const IDE_ORIGIN = `${new URL(window.location.origin).protocol}//ide.example.test:8443`

function makeReadyView(overrides: Partial<IdeViewState> = {}): IdeViewState {
  return {
    environmentId: ENV,
    viewId: VIEW,
    chatSpaceId: CHAT_SPACE,
    mode: 'create',
    status: 'ready',
    claimId: CLAIM,
    attempt: 1,
    daemonInstanceId: DAEMON,
    bindingEpoch: '7',
    entryUrl: `${IDE_ORIGIN}/ide/${ENV}/${VIEW}/__ide/bootstrap?token=t1`,
    iframeLoaded: true,
    workbenchReady: true,
    cookieStatus: 'idle',
    ...overrides,
  }
}

async function flushMicrotasks(): Promise<void> {
  await Promise.resolve()
  await Promise.resolve()
}

describe('useIdeSessionRenewal', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.clearAllMocks()
    probeMock.mockReset()
    renewMock.mockReset()
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('computes renewal timing solely from expiresAt - serverTime without trusting local wall clock', () => {
    expect(computeSessionRenewalDelayMs({ serverTime: 1000, expiresAt: 1000 }, 'probe')).toBeNull()
    expect(computeSessionRenewalDelayMs({ serverTime: 2000, expiresAt: 1000 }, 'renew')).toBeNull()

    const tenMinutes = 10 * 60 * 1000
    expect(computeSessionRenewalDelayMs({
      serverTime: 5_000_000,
      expiresAt: 5_000_000 + tenMinutes,
    }, 'probe')).toBe(tenMinutes - SESSION_RENEWAL_LEAD_MS)

    // Probe near expiry schedules immediate renewal; subsequent short-TTL renew avoids a 0ms loop
    expect(computeSessionRenewalDelayMs({ serverTime: 1000, expiresAt: 61_000 }, 'probe')).toBe(0)
    expect(computeSessionRenewalDelayMs({ serverTime: 1000, expiresAt: 61_000 }, 'renew')).toBe(30_000)
    expect(computeSessionRenewalDelayMs({ serverTime: 1000, expiresAt: 1500 }, 'renew')).toBe(
      MIN_SHORT_TTL_RENEWAL_DELAY_MS,
    )
  })

  it('schedules one silent POST renewal 5 minutes before expiry using serverTime delta and preserves binding', async () => {
    // Set local wall clock wildly skewed from serverTime to prove local wall clock is ignored.
    vi.setSystemTime(new Date('2099-01-01T00:00:00Z'))

    const onBindingConflict = vi.fn()
    const onProbeFailureOrStopped = vi.fn()
    const { result } = renderHook(() => {
      const viewsRef = useRef<Record<string, IdeViewState>>({ [VIEW]: makeReadyView() })
      const mountedRef = useRef(true)
      const renewal = useIdeSessionRenewal({
        viewsRef,
        mountedRef,
        sessionReady: () => true,
        updateView: (viewId, attempt, patch) => {
          const current = viewsRef.current[viewId]
          if (current == null || current.attempt !== attempt) return null
          const next = { ...current, ...patch }
          viewsRef.current = { ...viewsRef.current, [viewId]: next }
          return next
        },
        onBindingConflict,
        onProbeFailureOrStopped,
      })
      return { renewal, viewsRef }
    })

    const serverNow = 1_700_000_000_000
    const renewalEdge = serverNow + SESSION_RENEWAL_LEAD_MS + SESSION_PROBE_INTERVAL_MS
    const twelveHours = 12 * 60 * 60 * 1000
    probeMock
      .mockResolvedValueOnce({ serverTime: serverNow, expiresAt: renewalEdge })
      .mockResolvedValueOnce({
        serverTime: serverNow + SESSION_PROBE_INTERVAL_MS,
        expiresAt: renewalEdge,
      })
    renewMock.mockResolvedValueOnce({
      serverTime: serverNow + SESSION_PROBE_INTERVAL_MS,
      expiresAt: serverNow + SESSION_PROBE_INTERVAL_MS + twelveHours,
    })

    await act(async () => {
      result.current.renewal.probeViewSession(VIEW)
      await flushMicrotasks()
    })

    expect(probeMock).toHaveBeenCalledWith(`${IDE_ORIGIN}/ide/${ENV}/${VIEW}/__ide/session`)
    expect(result.current.viewsRef.current[VIEW]).toMatchObject({
      cookieStatus: 'active',
      sessionExpiresAt: renewalEdge,
      bindingEpoch: '7',
      entryUrl: `${IDE_ORIGIN}/ide/${ENV}/${VIEW}/__ide/bootstrap?token=t1`,
    })
    expect(renewMock).not.toHaveBeenCalled()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(SESSION_PROBE_INTERVAL_MS - 1)
      await flushMicrotasks()
    })
    expect(renewMock).not.toHaveBeenCalled()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(1)
      await vi.advanceTimersByTimeAsync(1)
      await flushMicrotasks()
    })
    expect(renewMock).toHaveBeenCalledTimes(1)
    expect(renewMock).toHaveBeenCalledWith(`${IDE_ORIGIN}/ide/${ENV}/${VIEW}/__ide/session`)
    expect(result.current.viewsRef.current[VIEW]).toMatchObject({
      cookieStatus: 'active',
      sessionExpiresAt: serverNow + SESSION_PROBE_INTERVAL_MS + twelveHours,
      bindingEpoch: '7',
      entryUrl: `${IDE_ORIGIN}/ide/${ENV}/${VIEW}/__ide/bootstrap?token=t1`,
    })
    expect(onBindingConflict).not.toHaveBeenCalled()
    expect(onProbeFailureOrStopped).not.toHaveBeenCalled()
  })

  it.each(['view', 'all'])('ignores a late probe after %s cleanup and same-binding restart', async scope => {
    const serverTime = 1_700_000_000_000
    const expiresAt = serverTime + 3_600_000
    let finishOld!: () => void
    probeMock.mockReturnValueOnce(new Promise(resolve => {
      finishOld = () => resolve({ serverTime, expiresAt: expiresAt - 1000 })
    })).mockResolvedValue({ serverTime, expiresAt })
    const view = makeReadyView()
    const { result } = renderHook(() => useIdeSessionRenewal({
      viewsRef: useRef({ [VIEW]: view }),
      mountedRef: useRef(true),
      sessionReady: () => true,
      updateView: (_, __, patch) => Object.assign(view, patch),
      onBindingConflict: vi.fn(),
    }))
    result.current.probeViewSession(VIEW)
    if (scope === 'view') result.current.clearViewSessionTimer(VIEW)
    else result.current.clearAllSessionTimers()
    result.current.probeViewSession(VIEW)
    await flushMicrotasks()
    expect(view.sessionExpiresAt).toBe(expiresAt)
    finishOld()
    await flushMicrotasks()
    expect(view.sessionExpiresAt).toBe(expiresAt)
    await vi.advanceTimersByTimeAsync(SESSION_PROBE_INTERVAL_MS)
    expect(probeMock).toHaveBeenCalledTimes(3)
  })

  it('periodically probes a bound view without extending its TTL and stops on explicit revocation', async () => {
    const onAuthorizationRevoked = vi.fn()
    const { result } = renderHook(() => {
      const viewsRef = useRef<Record<string, IdeViewState>>({ [VIEW]: makeReadyView() })
      const mountedRef = useRef(true)
      const renewal = useIdeSessionRenewal({
        viewsRef,
        mountedRef,
        sessionReady: () => true,
        updateView: (viewId, attempt, patch) => {
          const current = viewsRef.current[viewId]
          if (current == null || current.attempt !== attempt) return null
          const next = { ...current, ...patch }
          viewsRef.current = { ...viewsRef.current, [viewId]: next }
          return next
        },
        onBindingConflict: vi.fn(),
        onAuthorizationRevoked,
      })
      return { renewal, viewsRef }
    })

    const serverTime = 1_700_000_000_000
    const expiresAt = serverTime + 12 * 60 * 60 * 1000
    probeMock
      .mockResolvedValueOnce({ serverTime, expiresAt })
      .mockResolvedValueOnce({ serverTime: serverTime + SESSION_PROBE_INTERVAL_MS, expiresAt })
      .mockRejectedValueOnce(
        new ApiError(
          'access revoked',
          403,
          'unauthorized',
          undefined,
          'CHAT_SPACE_ACCESS_REVOKED',
        ),
      )

    await act(async () => {
      result.current.renewal.probeViewSession(VIEW)
      await flushMicrotasks()
    })
    expect(probeMock).toHaveBeenCalledTimes(1)
    expect(result.current.viewsRef.current[VIEW]?.sessionExpiresAt).toBe(expiresAt)
    expect(renewMock).not.toHaveBeenCalled()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(SESSION_PROBE_INTERVAL_MS - 1)
    })
    expect(probeMock).toHaveBeenCalledTimes(1)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(1)
      await flushMicrotasks()
    })
    expect(probeMock).toHaveBeenCalledTimes(2)
    expect(result.current.viewsRef.current[VIEW]?.sessionExpiresAt).toBe(expiresAt)
    expect(renewMock).not.toHaveBeenCalled()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(SESSION_PROBE_INTERVAL_MS)
      await flushMicrotasks()
    })
    expect(probeMock).toHaveBeenCalledTimes(3)
    expect(probeMock).toHaveBeenLastCalledWith(`${IDE_ORIGIN}/ide/${ENV}/${VIEW}/__ide/session`)
    expect(onAuthorizationRevoked).toHaveBeenCalledExactlyOnceWith(VIEW)
    expect(renewMock).not.toHaveBeenCalled()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    expect(probeMock).toHaveBeenCalledTimes(3)
  })

  it('stops periodic polling on a transient 503 without looping', async () => {
    const { result } = renderHook(() => {
      const viewsRef = useRef<Record<string, IdeViewState>>({ [VIEW]: makeReadyView() })
      const mountedRef = useRef(true)
      const renewal = useIdeSessionRenewal({
        viewsRef,
        mountedRef,
        sessionReady: () => true,
        updateView: (viewId, attempt, patch) => {
          const current = viewsRef.current[viewId]
          if (current == null || current.attempt !== attempt) return null
          const next = { ...current, ...patch }
          viewsRef.current = { ...viewsRef.current, [viewId]: next }
          return next
        },
        onBindingConflict: vi.fn(),
      })
      return { renewal, viewsRef }
    })
    const serverTime = 1_700_000_000_000
    probeMock
      .mockResolvedValueOnce({ serverTime, expiresAt: serverTime + 12 * 60 * 60 * 1000 })
      .mockRejectedValueOnce(new ApiError('no ready route', 503, 'unavailable'))

    await act(async () => {
      result.current.renewal.probeViewSession(VIEW)
      await flushMicrotasks()
    })
    await act(async () => {
      await vi.advanceTimersByTimeAsync(SESSION_PROBE_INTERVAL_MS)
      await flushMicrotasks()
    })
    expect(probeMock).toHaveBeenCalledTimes(2)
    expect(result.current.viewsRef.current[VIEW]?.cookieStatus).toBe('unavailable')

    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    expect(probeMock).toHaveBeenCalledTimes(2)
    expect(renewMock).not.toHaveBeenCalled()
  })

  it('handles 401 by stopping renewal, 409 by triggering binding recovery, and 503 by waiting for recovery event', async () => {
    const onBindingConflict = vi.fn()
    const onProbeFailureOrStopped = vi.fn()
    const onAuthorizationRevoked = vi.fn()
    const { result } = renderHook(() => {
      const viewsRef = useRef<Record<string, IdeViewState>>({ [VIEW]: makeReadyView() })
      const mountedRef = useRef(true)
      const renewal = useIdeSessionRenewal({
        viewsRef,
        mountedRef,
        sessionReady: () => true,
        updateView: (viewId, attempt, patch) => {
          const current = viewsRef.current[viewId]
          if (current == null || current.attempt !== attempt) return null
          const next = { ...current, ...patch }
          viewsRef.current = { ...viewsRef.current, [viewId]: next }
          return next
        },
        onBindingConflict,
        onProbeFailureOrStopped,
        onAuthorizationRevoked,
      })
      return { renewal, viewsRef }
    })

    // 503 during renewal keeps view state and waits until retryUnavailableViewsForEnvironment runs
    const serverNow = 1_700_000_000_000
    probeMock.mockResolvedValueOnce({
      serverTime: serverNow,
      expiresAt: serverNow + SESSION_RENEWAL_LEAD_MS,
    })
    await act(async () => {
      result.current.renewal.probeViewSession(VIEW)
      await flushMicrotasks()
    })

    renewMock.mockRejectedValueOnce(new ApiError('no ready owner', 503, 'unavailable'))
    await act(async () => {
      vi.advanceTimersByTime(60 * 1000)
      await flushMicrotasks()
    })
    expect(result.current.viewsRef.current[VIEW]?.cookieStatus).toBe('unavailable')
    expect(result.current.viewsRef.current[VIEW]?.entryUrl).toBe(`${IDE_ORIGIN}/ide/${ENV}/${VIEW}/__ide/bootstrap?token=t1`)

    // Waiting: advancing time further does NOT loop POST on 503
    await act(async () => {
      vi.advanceTimersByTime(60_000)
      await flushMicrotasks()
    })
    expect(renewMock).toHaveBeenCalledTimes(1)

    // Environment recovers -> deferred POST runs once
    renewMock.mockResolvedValueOnce({ serverTime: serverNow + 120_000, expiresAt: serverNow + 3600_000 })
    await act(async () => {
      result.current.renewal.retryUnavailableViewsForEnvironment(ENV)
      await flushMicrotasks()
    })
    expect(renewMock).toHaveBeenCalledTimes(2)
    expect(result.current.viewsRef.current[VIEW]?.cookieStatus).toBe('active')

    // 409 triggers binding recovery
    probeMock.mockRejectedValueOnce(new ApiError('stale epoch', 409, 'conflict'))
    await act(async () => {
      result.current.renewal.probeViewSession(VIEW)
      await flushMicrotasks()
    })
    expect(onBindingConflict).toHaveBeenCalledWith(VIEW)
    expect(result.current.viewsRef.current[VIEW]?.cookieStatus).toBe('idle')

    // 401 stops renewal and marks cookie expired without retrying
    probeMock.mockRejectedValueOnce(new ApiError('expired', 401, 'unauthorized'))
    await act(async () => {
      result.current.renewal.probeViewSession(VIEW)
      await flushMicrotasks()
    })
    expect(result.current.viewsRef.current[VIEW]?.cookieStatus).toBe('expired')
    expect(onAuthorizationRevoked).not.toHaveBeenCalled()
    expect(onProbeFailureOrStopped).toHaveBeenCalledWith(VIEW)
    await act(async () => {
      vi.advanceTimersByTime(24 * 60 * 60 * 1000)
      await flushMicrotasks()
    })
    expect(renewMock).toHaveBeenCalledTimes(2)

    // Only the explicit authoritative revocation reason is definitive; a generic 403 remains retryable.
    probeMock.mockRejectedValueOnce(new ApiError('request denied', 403, 'unauthorized'))
    await act(async () => {
      result.current.renewal.probeViewSession(VIEW)
      await flushMicrotasks()
    })
    expect(result.current.viewsRef.current[VIEW]?.cookieStatus).toBe('probe-error')
    expect(onAuthorizationRevoked).not.toHaveBeenCalled()
    const probesAfterGeneric403 = probeMock.mock.calls.length
    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    expect(probeMock).toHaveBeenCalledTimes(probesAfterGeneric403)

    probeMock.mockRejectedValueOnce(
      new ApiError('access revoked', 403, 'unauthorized', undefined, 'CHAT_SPACE_ACCESS_REVOKED'),
    )
    await act(async () => {
      result.current.renewal.probeViewSession(VIEW)
      await flushMicrotasks()
    })
    expect(onAuthorizationRevoked).toHaveBeenCalledExactlyOnceWith(VIEW)
    expect(result.current.viewsRef.current[VIEW]?.cookieStatus).toBe('probe-error')
  })

  it('stops after a rejected probe fetch without reporting an active cookie or scheduling another request', async () => {
    const onProbeFailureOrStopped = vi.fn()
    const { result } = renderHook(() => {
      const viewsRef = useRef<Record<string, IdeViewState>>({ [VIEW]: makeReadyView() })
      const mountedRef = useRef(true)
      const renewal = useIdeSessionRenewal({
        viewsRef,
        mountedRef,
        sessionReady: () => true,
        updateView: (viewId, attempt, patch) => {
          const current = viewsRef.current[viewId]
          if (current == null || current.attempt !== attempt) return null
          const next = { ...current, ...patch }
          viewsRef.current = { ...viewsRef.current, [viewId]: next }
          return next
        },
        onBindingConflict: vi.fn(),
        onProbeFailureOrStopped,
      })
      return { renewal, viewsRef }
    })
    const actual = await vi.importActual<typeof ideService>('@/features/environment/ide/environment-ide-service')
    probeMock.mockImplementationOnce(actual.probeIdeViewSession)
    vi.stubGlobal('fetch', vi.fn().mockRejectedValueOnce(new TypeError('Failed to fetch')))

    await act(async () => {
      result.current.renewal.probeViewSession(VIEW)
      await flushMicrotasks()
    })

    expect(result.current.viewsRef.current[VIEW]?.cookieStatus).toBe('probe-error')
    expect(result.current.viewsRef.current[VIEW]?.sessionExpiresAt).toBeNull()
    expect(onProbeFailureOrStopped).toHaveBeenCalledExactlyOnceWith(VIEW)
    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    expect(probeMock).toHaveBeenCalledTimes(1)
    expect(renewMock).not.toHaveBeenCalled()
  })

  it('stops after a rejected renewal fetch without retaining active cookie status or scheduling another request', async () => {
    const onProbeFailureOrStopped = vi.fn()
    const { result } = renderHook(() => {
      const viewsRef = useRef<Record<string, IdeViewState>>({ [VIEW]: makeReadyView() })
      const mountedRef = useRef(true)
      const renewal = useIdeSessionRenewal({
        viewsRef,
        mountedRef,
        sessionReady: () => true,
        updateView: (viewId, attempt, patch) => {
          const current = viewsRef.current[viewId]
          if (current == null || current.attempt !== attempt) return null
          const next = { ...current, ...patch }
          viewsRef.current = { ...viewsRef.current, [viewId]: next }
          return next
        },
        onBindingConflict: vi.fn(),
        onProbeFailureOrStopped,
      })
      return { renewal, viewsRef }
    })
    const serverTime = 1_700_000_000_000
    probeMock.mockResolvedValueOnce({
      serverTime,
      expiresAt: serverTime + SESSION_RENEWAL_LEAD_MS,
    })
    const actual = await vi.importActual<typeof ideService>('@/features/environment/ide/environment-ide-service')
    renewMock.mockImplementationOnce(actual.renewIdeViewSession)
    vi.stubGlobal('fetch', vi.fn().mockRejectedValueOnce(new TypeError('Failed to fetch')))

    await act(async () => {
      result.current.renewal.probeViewSession(VIEW)
      await flushMicrotasks()
    })
    expect(result.current.viewsRef.current[VIEW]?.cookieStatus).toBe('active')

    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
      await flushMicrotasks()
    })
    expect(renewMock).toHaveBeenCalledExactlyOnceWith(`${IDE_ORIGIN}/ide/${ENV}/${VIEW}/__ide/session`)
    expect(result.current.viewsRef.current[VIEW]?.cookieStatus).toBe('probe-error')
    expect(result.current.viewsRef.current[VIEW]?.sessionExpiresAt).toBeNull()
    expect(onProbeFailureOrStopped).toHaveBeenCalledExactlyOnceWith(VIEW)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000)
    })
    expect(probeMock).toHaveBeenCalledTimes(1)
    expect(renewMock).toHaveBeenCalledTimes(1)
  })

  it('recomputes session expiry on visibility restore and does not loop on timeout', async () => {
    const { result } = renderHook(() => {
      const viewsRef = useRef<Record<string, IdeViewState>>({ [VIEW]: makeReadyView() })
      const mountedRef = useRef(true)
      const renewal = useIdeSessionRenewal({
        viewsRef,
        mountedRef,
        sessionReady: () => true,
        updateView: (viewId, attempt, patch) => {
          const current = viewsRef.current[viewId]
          if (current == null || current.attempt !== attempt) return null
          const next = { ...current, ...patch }
          viewsRef.current = { ...viewsRef.current, [viewId]: next }
          return next
        },
        onBindingConflict: vi.fn(),
      })
      return { renewal, viewsRef }
    })

    const serverNow = 1_700_000_000_000
    probeMock.mockResolvedValueOnce({ serverTime: serverNow, expiresAt: serverNow + 20 * 60 * 1000 })
    await act(async () => {
      result.current.renewal.probeViewSession(VIEW)
      await flushMicrotasks()
    })
    expect(probeMock).toHaveBeenCalledTimes(1)

    // Tab goes hidden and returns -> re-probes GET and recalculates timer
    let hidden = true
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      get: () => (hidden ? 'hidden' : 'visible'),
    })
    probeMock.mockResolvedValueOnce({ serverTime: serverNow + 16 * 60 * 1000, expiresAt: serverNow + 20 * 60 * 1000 })
    await act(async () => {
      document.dispatchEvent(new Event('visibilitychange'))
      hidden = false
      document.dispatchEvent(new Event('visibilitychange'))
      await flushMicrotasks()
    })
    expect(probeMock).toHaveBeenCalledTimes(2)

    // Remaining <= 5 min on restore probe -> triggers immediate POST renewal; timeout stops looping
    renewMock.mockRejectedValueOnce(new ApiError('Request timeout', undefined, 'timeout'))
    await act(async () => {
      vi.advanceTimersByTime(0)
      await flushMicrotasks()
    })
    expect(renewMock).toHaveBeenCalledTimes(1)
    expect(result.current.viewsRef.current[VIEW]?.cookieStatus).toBe('probe-error')

    await act(async () => {
      vi.advanceTimersByTime(60 * 60 * 1000)
      await flushMicrotasks()
    })
    expect(renewMock).toHaveBeenCalledTimes(1)
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      value: 'visible',
    })
  })
})
