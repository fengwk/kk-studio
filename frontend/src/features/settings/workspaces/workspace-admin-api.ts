import { executeFetch } from '@/shared/api/client'

// The admin routes are not in this slice's generated API snapshot.
interface WorkspaceDefaults {
  defaultAgentName?: string | null
  defaultEnvironmentId?: string | null
  defaultYoloEnabled: boolean
}

export interface WorkspaceDTO extends WorkspaceDefaults {
  id: string
  title: string
  archivedAt?: string | null
  version: string
}

export interface WorkspaceMemberDTO {
  userId: string
  username: string
  enabled: boolean
}

interface WorkspaceCreateDTO extends Partial<WorkspaceDefaults> {
  title: string
  rootFolderName: string
}

export interface WorkspacePatchDTO extends Partial<WorkspaceDefaults> {
  expectedVersion: string
  title?: string
  archived?: boolean
}

const workspacesPath = '/api/admin/workspaces'
const workspacePath = (workspaceId: string) => `${workspacesPath}/${encodeURIComponent(workspaceId)}`
const membersPath = (workspaceId: string) => `${workspacePath(workspaceId)}/members`

export const adminWorkspaceKeys = {
  list: (adminId: string) => ['admin-workspaces', adminId] as const,
  members: (adminId: string, workspaceId: string) => ['admin-workspaces', adminId, workspaceId, 'members'] as const,
}

export const workspaceAdminApi = {
  list: (signal: AbortSignal) => executeFetch<WorkspaceDTO[]>(workspacesPath, { signal }),
  create: (body: WorkspaceCreateDTO, idempotencyKey: string) =>
    executeFetch<WorkspaceDTO>(workspacesPath, { method: 'POST', body, idempotencyKey }),
  patch: (workspaceId: string, body: WorkspacePatchDTO) =>
    executeFetch<WorkspaceDTO>(workspacePath(workspaceId), { method: 'PATCH', body }),
  members: (workspaceId: string, signal: AbortSignal) => executeFetch<WorkspaceMemberDTO[]>(membersPath(workspaceId), { signal }),
  setMember: (workspaceId: string, userId: string, assigned: boolean) =>
    executeFetch<void>(`${membersPath(workspaceId)}/${encodeURIComponent(userId)}`, { method: assigned ? 'PUT' : 'DELETE' }),
}
