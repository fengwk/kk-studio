import { request } from '@/shared/api/client'
import type { WorkspaceCreateDTO, WorkspacePatchDTO } from '@/shared/api/generated/contracts'

export const adminWorkspaceKeys = {
  list: (adminId: string) => ['admin-workspaces', adminId] as const,
  members: (adminId: string, workspaceId: string) => ['admin-workspaces', adminId, workspaceId, 'members'] as const,
}

export const workspaceAdminApi = {
  list: (signal: AbortSignal) => request('GET /api/admin/workspaces', {}, { signal }),
  create: (body: WorkspaceCreateDTO, idempotencyKey: string) =>
    request('POST /api/admin/workspaces', { body }, { idempotencyKey }),
  patch: (workspaceId: string, body: WorkspacePatchDTO) =>
    request('PATCH /api/admin/workspaces/{workspaceId}', { path: { workspaceId }, body }),
  members: (workspaceId: string, signal: AbortSignal) =>
    request('GET /api/admin/workspaces/{workspaceId}/members', { path: { workspaceId } }, { signal }),
  setMember: (workspaceId: string, userId: string, assigned: boolean): Promise<void> =>
    request(assigned ? 'PUT /api/admin/workspaces/{workspaceId}/members/{userId}' : 'DELETE /api/admin/workspaces/{workspaceId}/members/{userId}',
      { path: { workspaceId, userId } }),
}
