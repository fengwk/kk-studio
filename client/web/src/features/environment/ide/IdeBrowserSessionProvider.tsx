import { useCallback, useRef, useState, type PropsWithChildren } from 'react'
import { IdeBrowserContext } from './ide-workspace-context'
import { useIdeBrowserSession } from './ide-browser-session'
import { initializeIdeSession, type IdeSessionStorage } from './ide-session-state'

// A route remount in this document must not re-probe an identity already used on its event socket.
const documentSessions = new Map<string, string>()

export function IdeBrowserSessionProvider({ children, userId, storage, onClone }: PropsWithChildren<{
  userId: string
  storage?: IdeSessionStorage
  onClone?: () => void
}>) {
  const [initial] = useState(() => {
    const snapshot = initializeIdeSession(userId, storage)
    return { ...snapshot, restored: snapshot.restored && documentSessions.get(userId) !== snapshot.browserSessionId }
  })
  const lifecycle = useRef<{ suspend: () => void; restore: () => void } | null>(null)
  const observeLifecycle = useCallback((observer: NonNullable<typeof lifecycle.current>) => {
    lifecycle.current = observer
    return () => { if (lifecycle.current === observer) lifecycle.current = null }
  }, [])
  const session = useIdeBrowserSession({
    userId, initial, storage,
    onClone: id => {
      onClone?.()
      documentSessions.set(userId, id)
    },
    onSuspend: () => lifecycle.current?.suspend(),
    onRestore: id => {
      documentSessions.set(userId, id)
      lifecycle.current?.restore()
    },
  })
  return <IdeBrowserContext.Provider value={{ session, initial, storage, observeLifecycle }}>
    {children}
  </IdeBrowserContext.Provider>
}
