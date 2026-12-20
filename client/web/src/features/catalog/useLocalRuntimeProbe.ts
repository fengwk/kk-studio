import { useEffect, useState } from 'react'
import { listLocalRuntimes, type LocalRuntime } from '@/features/environment/local-resources'

export interface LocalRuntimeProbeState {
  status: 'idle' | 'loading' | 'ready' | 'error'
  runtimes: LocalRuntime[]
  retry: () => void
}

/** Probe the selected Environment on demand; offline Environments keep their editable fallback options. */
export function useLocalRuntimeProbe(environmentId: string, enabled: boolean): LocalRuntimeProbeState {
  const [attempt, setAttempt] = useState(0)
  const [state, setState] = useState<{ status: LocalRuntimeProbeState['status']; runtimes: LocalRuntime[] }>({
    status: 'idle',
    runtimes: [],
  })

  useEffect(() => {
    if (!enabled || environmentId === '') {
      setState({ status: 'idle', runtimes: [] })
      return
    }
    const controller = new AbortController()
    setState({ status: 'loading', runtimes: [] })
    listLocalRuntimes(environmentId, controller.signal).then(
      (runtimes) => {
        if (!controller.signal.aborted) {
          setState({ status: 'ready', runtimes })
        }
      },
      (error: unknown) => {
        if (controller.signal.aborted) {
          return
        }
        if (error instanceof DOMException && error.name === 'AbortError') {
          return
        }
        setState({ status: 'error', runtimes: [] })
      },
    )
    return () => controller.abort()
  }, [attempt, enabled, environmentId])

  return {
    ...state,
    retry: () => setAttempt((value) => value + 1),
  }
}
