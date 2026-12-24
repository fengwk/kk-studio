import { useCallback, useRef } from 'react'
import type { IdeReconcileOptions } from '@/features/environment/ide/ide-claim'

export interface IdeReleaseRetryOptions {
  canRun: (viewId: string) => boolean
  reconcile: (
    viewId: string,
    reason: 'retry',
    options: IdeReconcileOptions,
    releaseAttempt: number,
  ) => void
}

/**
 * 等待其他窗口释放视图期间的退避重试：首次 500ms，之后每次翻倍，上限 8s。
 * 同一视图同一时刻只保留一个定时器，且当前不能运行时不再排期。
 */
export function useIdeReleaseRetry({ canRun, reconcile }: IdeReleaseRetryOptions) {
  const releaseRetries = useRef(new Map<string, { timer?: ReturnType<typeof setTimeout>; delay: number }>())

  const clearReleaseRetries = useCallback(() => {
    for (const { timer } of releaseRetries.current.values()) clearTimeout(timer)
    releaseRetries.current.clear()
  }, [])

  function stopReleaseRetry(viewId: string) {
    clearTimeout(releaseRetries.current.get(viewId)?.timer)
    releaseRetries.current.delete(viewId)
  }

  function scheduleReleaseRetry(viewId: string, attempt: number) {
    const previous = releaseRetries.current.get(viewId)
    if (previous?.timer != null || !canRun(viewId)) return
    const delay = previous == null ? 500 : Math.min(previous.delay * 2, 8000)
    const timer = setTimeout(() => {
      releaseRetries.current.set(viewId, { delay })
      reconcile(viewId, 'retry', { allowRebind: true }, attempt)
    }, delay)
    releaseRetries.current.set(viewId, { timer, delay })
  }

  return { clearReleaseRetries, stopReleaseRetry, scheduleReleaseRetry }
}
