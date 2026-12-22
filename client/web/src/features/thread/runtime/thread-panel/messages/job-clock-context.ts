import { createContext, useContext, useState } from 'react'

export const JobClockContext = createContext<number | null>(null)
export function useJobClock() {
  const [initial] = useState(Date.now)
  return useContext(JobClockContext) ?? initial
}
