import { useState } from 'react'
import { useQueryClient, type QueryKey } from '@tanstack/react-query'
import { chatSpaceKeys } from './queries'

// Activity hides the workbench during membership rechecks, disconnecting query observers.
// Keep the write's outcome in local state so it settles even if an event hides the dialog mid-write.
export function useSpaceWrite(spaceId: string) {
  const client = useQueryClient()
  const [pending, setPending] = useState(false)
  const [error, setError] = useState<unknown>(null)
  async function run(write: () => Promise<unknown>, onSuccess?: () => void, queryKey: QueryKey = chatSpaceKeys.space(spaceId)) {
    if (pending) return
    setPending(true)
    setError(null)
    try {
      await write()
      onSuccess?.()
    } catch (failure) {
      setError(failure)
    } finally {
      await client.invalidateQueries({ queryKey })
      setPending(false)
    }
  }
  return { run, pending, error, reset: () => setError(null) }
}
