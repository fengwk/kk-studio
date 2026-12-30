import { request } from '@/shared/api/client'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { isRecord } from '@/shared/lib/value'
import type { TabApi } from './model'

export async function resolveThread(threadId: string, signal: AbortSignal) {
  const value: unknown = await request('GET /api/workbench/threads/{threadId}', { path: { threadId } }, { signal })
  if (!isRecord(value) || !isCanonicalPositiveSigned64(value.spaceId) || !isCanonicalPositiveSigned64(value.sessionId)) {
    throw new Error('Invalid thread location')
  }
  return { spaceId: value.spaceId, sessionId: value.sessionId }
}

export const tabApi: TabApi = {
  list: () => request('GET /api/workbench/tabs', {}),
  create: body => request('POST /api/workbench/tabs', { body }),
  patch: (id, body) => request('PATCH /api/workbench/tabs/{id}', { path: { id }, body }),
  remove: async (id, expectedVersion) => {
    await request('DELETE /api/workbench/tabs/{id}', { path: { id }, query: { expectedVersion } })
  },
}
