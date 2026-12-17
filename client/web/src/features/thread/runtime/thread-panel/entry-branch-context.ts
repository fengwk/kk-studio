import { createContext, useContext } from 'react'

/** Actions receive the visible turn's exact TURN_END entry ID. */
type EntryCutActions = {
  branch: (endEntryId: string) => void
  fork: (endEntryId: string) => void
}

export const EntryCutContext = createContext<EntryCutActions | null>(null)

export function useEntryCutActions() {
  return useContext(EntryCutContext)
}
