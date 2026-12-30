import { request } from '@/shared/api/client'
import type { TabApi } from './model'

export const tabApi: TabApi = {
  list: () => request('GET /api/workbench/tabs', {}),
  create: body => request('POST /api/workbench/tabs', { body }),
  patch: (id, body) => request('PATCH /api/workbench/tabs/{id}', { path: { id }, body }),
  remove: async (id, expectedVersion) => {
    await request('DELETE /api/workbench/tabs/{id}', { path: { id }, query: { expectedVersion } })
  },
}
