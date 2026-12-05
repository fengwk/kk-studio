import { createContext, useContext } from 'react'

/** The callback receives the visible turn's exact TURN_END entry ID. */
type EntryForkRequest = ((endEntryId: string) => void) | null

export const EntryForkContext = createContext<EntryForkRequest>(null)

export function useEntryForkRequest(): EntryForkRequest {
  return useContext(EntryForkContext)
}
