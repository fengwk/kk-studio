import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { isIdeDirectory } from './ide-session-state'

export type IdeTabIntent = { environmentId: string; directory?: string }

export function ideTabHref(spaceId: string, environmentId: string, directory?: string): string {
  const params = new URLSearchParams({ ide: environmentId })
  if (directory !== undefined) params.set('directory', directory)
  return `/spaces/${encodeURIComponent(spaceId)}#${params}`
}

export function parseIdeTabIntent(hash: string): IdeTabIntent | undefined {
  const params = new URLSearchParams(hash.slice(1))
  const environmentId = params.get('ide')
  const directory = params.get('directory')
  if (!isCanonicalPositiveSigned64(environmentId) || (directory !== null && !isIdeDirectory(directory))) return undefined
  return directory === null ? { environmentId } : { environmentId, directory }
}
