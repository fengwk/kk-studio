import { createContext, useContext, useEffect } from 'react'

export interface ThreadMergeLocks {
  lockedThreadIds: ReadonlySet<string>
  reportThreadMergeLock: (threadId: string, locked: boolean) => void
}

const NOOP_REPORT = () => {}

export const ThreadMergeLocksContext = createContext<ThreadMergeLocks>({
  lockedThreadIds: new Set(),
  reportThreadMergeLock: NOOP_REPORT,
})

/** Panes report observed merge locks so shared directory actions can disable conflicting deletes. */
export function useReportThreadMergeLock(threadId: string, locked: boolean): void {
  const { reportThreadMergeLock } = useContext(ThreadMergeLocksContext)
  useEffect(() => {
    reportThreadMergeLock(threadId, locked)
    return () => reportThreadMergeLock(threadId, false)
  }, [locked, reportThreadMergeLock, threadId])
}
