import { createContext, useContext, useEffect, useState, type ReactNode } from 'react'

const JobClockContext = createContext<number | null>(null)

/** One visible-page clock per thread panel, only while snapshot jobs are alive. */
export function JobClock({ active, children }: { active: boolean; children: ReactNode }) {
  const [now, setNow] = useState(Date.now)
  useEffect(() => {
    if (!active) return
    let timer: ReturnType<typeof setInterval> | undefined
    const sync = () => {
      clearInterval(timer)
      if (!document.hidden) {
        setNow(Date.now())
        timer = setInterval(() => setNow(Date.now()), 1000)
      }
    }
    document.addEventListener('visibilitychange', sync)
    sync()
    return () => { clearInterval(timer); document.removeEventListener('visibilitychange', sync) }
  }, [active])
  return <JobClockContext.Provider value={now}>{children}</JobClockContext.Provider>
}

export function useJobClock() { return useContext(JobClockContext) ?? Date.now() }
