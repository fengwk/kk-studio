import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { createUuid } from '@/shared/lib/uuid'
import { saveIdeSession, type IdeSessionLoadResult, type IdeSessionStorage } from './ide-session-state'

export type IdeBrowserSessionStatus = 'initializing' | 'ready' | 'cloned' | 'suspended'

export interface IdeBrowserSessionState {
  browserSessionId: string
  status: IdeBrowserSessionStatus
  sessionSaved: boolean
}

export function isIdeBrowserSessionReady(status: IdeBrowserSessionStatus): boolean {
  return status === 'ready' || status === 'cloned'
}

interface UseIdeBrowserSessionOptions {
  userId: string
  initial: IdeSessionLoadResult
  storage?: IdeSessionStorage
  onClone: (browserSessionId: string) => void
  onRestore: (browserSessionId: string) => void
  onSuspend: () => void
}

interface ProbeMessage {
  type: 'probe' | 'ready'
  browserSessionId: string
  documentId: string
  probeId: string
}

const PROBE_TIMEOUT_MS = 150
const documentId = createUuid()

function createChannel(userId: string): BroadcastChannel | null {
  if (typeof BroadcastChannel === 'undefined') return null
  try {
    return new BroadcastChannel(`kk-studio.ide-browser-session:${userId}`)
  } catch {
    return null
  }
}

/** Same-origin duplication hint only. A missing reply says nothing about the server binding. */
export function useIdeBrowserSession(options: UseIdeBrowserSessionOptions): IdeBrowserSessionState {
  const { initial, userId, storage } = options
  const [state, setState] = useState<IdeBrowserSessionState>(() => ({
    browserSessionId: initial.browserSessionId,
    status: 'initializing',
    sessionSaved: initial.sessionSaved,
  }))
  const shouldProbe = !initial.recoveryError && (initial.restored ?? initial.sessionSaved)
  const current = useRef(state)
  const callbacks = useRef(options)
  useLayoutEffect(() => { callbacks.current = options }, [options])

  useEffect(() => {
    let channel: BroadcastChannel | null = null
    let timer: ReturnType<typeof setTimeout> | undefined
    let probeId: string | undefined
    let activeStatus: 'ready' | 'cloned' = current.current.status === 'cloned' ? 'cloned' : 'ready'
    let cancelled = false

    function stopProbe() {
      clearTimeout(timer)
      probeId = undefined
    }
    function publish(next: IdeBrowserSessionState) {
      current.current = next
      setState(next)
    }
    function finish() {
      stopProbe()
      publish({ ...current.current, status: activeStatus })
      callbacks.current.onRestore(current.current.browserSessionId)
    }
    function onMessage({ data }: MessageEvent<ProbeMessage>) {
      if (data == null || data.documentId === documentId || data.browserSessionId !== current.current.browserSessionId) return
      if (data.type === 'probe' && isIdeBrowserSessionReady(current.current.status)) {
        channel?.postMessage({ ...data, type: 'ready', documentId } satisfies ProbeMessage)
      } else if (data.type === 'ready' && probeId != null && data.probeId === probeId) {
        stopProbe()
        const browserSessionId = createUuid()
        activeStatus = 'cloned'
        const sessionSaved = saveIdeSession(userId, browserSessionId, {}, storage)
        publish({ browserSessionId, status: 'cloned', sessionSaved })
        callbacks.current.onClone(browserSessionId)
      }
    }
    function listen() {
      channel = createChannel(userId)
      channel?.addEventListener('message', onMessage)
      return channel
    }
    function stopListening() {
      stopProbe()
      channel?.close()
      channel = null
    }
    function suspend() {
      callbacks.current.onSuspend()
      stopListening()
      publish({ ...current.current, status: 'suspended' })
    }
    function restore(event: PageTransitionEvent) {
      if (!event.persisted || current.current.status !== 'suspended') return
      listen()
      finish()
    }

    const startupChannel = listen()
    if (startupChannel != null && shouldProbe && current.current.status === 'initializing') {
      probeId = createUuid()
      startupChannel.postMessage({ type: 'probe', browserSessionId: current.current.browserSessionId, documentId, probeId } satisfies ProbeMessage)
      timer = setTimeout(finish, PROBE_TIMEOUT_MS)
    } else if (current.current.status === 'initializing') {
      queueMicrotask(() => { if (!cancelled && current.current.status === 'initializing') finish() })
    }
    window.addEventListener('pagehide', suspend)
    window.addEventListener('pageshow', restore)
    return () => {
      cancelled = true
      stopListening()
      window.removeEventListener('pagehide', suspend)
      window.removeEventListener('pageshow', restore)
    }
  }, [shouldProbe, storage, userId])

  return state
}
