import { request } from '@/shared/api/client'
import type {
  SpaceDeleteDTO,
  SpaceTransferDTO,
  SpaceCreateDTO,
  SpacePatchDTO,
  SpaceFolderCreateDTO,
  SpaceFolderPatchDTO,
  SpaceFolderPositionDTO,
  SpaceSessionPositionDTO,
  SpaceSessionPatchDTO,
  SpaceSessionCreateDTO,
  HostDirectoryQuery,
} from '@/shared/api/generated/contracts'
import type { TreeDrop, TreeRow } from './resource-tree'

export const listSpaces = (signal?: AbortSignal) => request('GET /api/spaces', {}, { signal })
export const createSpace = (body: SpaceCreateDTO) => request('POST /api/spaces', { body })
export const renameSpace = (spaceId: string, body: SpacePatchDTO) =>
  request('PATCH /api/spaces/{spaceId}', { path: { spaceId }, body })
export const transferSpace = (spaceId: string, body: SpaceTransferDTO) =>
  request('PUT /api/spaces/{spaceId}/owner', { path: { spaceId }, body })
export const deleteSpace = (spaceId: string, body: SpaceDeleteDTO) =>
  request('DELETE /api/spaces/{spaceId}', { path: { spaceId }, body })
export const listSchedules = (signal?: AbortSignal) => request('GET /api/schedules', {}, { signal })
export const getSpaceTree = (spaceId: string, signal?: AbortSignal) =>
  request('GET /api/spaces/{spaceId}/tree', { path: { spaceId } }, { signal })

export const createFolder = (spaceId: string, body: SpaceFolderCreateDTO) =>
  request('POST /api/spaces/{spaceId}/folders', { path: { spaceId }, body })
export const createSpaceSession = (spaceId: string, body: SpaceSessionCreateDTO, idempotencyKey: string) =>
  request('POST /api/spaces/{spaceId}/sessions', { path: { spaceId }, body }, { idempotencyKey })

export async function renameTreeRow(spaceId: string, row: TreeRow, name: string, expectedName: string) {
  if (row.kind === 'folder') {
    const body: SpaceFolderPatchDTO = { name, expectedName }
    return request('PATCH /api/spaces/{spaceId}/folders/{folderId}', {
      path: { spaceId, folderId: row.id }, body,
    })
  }
  if (row.kind === 'session') {
    const body: SpaceSessionPatchDTO = { title: name, expectedTitle: expectedName }
    return request('PATCH /api/spaces/{spaceId}/sessions/{id}', {
      path: { spaceId, id: row.id }, body,
    })
  }
  return request('PATCH /api/spaces/{spaceId}/threads/{threadId}', {
    path: { spaceId, threadId: row.id }, body: { name, expectedName },
  })
}

export function moveTreeRow(spaceId: string, row: TreeRow, drop: TreeDrop) {
  const anchor = { beforeId: drop.beforeId ?? undefined, afterId: drop.afterId }
  if (row.kind === 'folder') {
    const body: SpaceFolderPositionDTO = { parentId: drop.parentId, expectedParentId: row.parentId, ...anchor }
    return request('PUT /api/spaces/{spaceId}/folders/{folderId}/position', {
      path: { spaceId, folderId: row.id }, body,
    })
  }
  if (row.kind === 'session') {
    const body: SpaceSessionPositionDTO = { folderId: drop.parentId, expectedFolderId: row.parentId, ...anchor }
    return request('PUT /api/spaces/{spaceId}/sessions/{id}/position', {
      path: { spaceId, id: row.id }, body,
    })
  }
  throw new Error('This directory item cannot be moved yet')
}

export const deleteFolder = (spaceId: string, folderId: string) =>
  request('DELETE /api/spaces/{spaceId}/folders/{folderId}', { path: { spaceId, folderId } })
export const deleteBranch = (spaceId: string, threadId: string, confirmation: string, lastBranch: boolean) =>
  request('DELETE /api/spaces/{spaceId}/threads/{threadId}', { path: { spaceId, threadId }, body: { confirmation, lastBranch } })

export const listSpaceMembers = (spaceId: string, signal?: AbortSignal) =>
  request('GET /api/spaces/{spaceId}/members', { path: { spaceId } }, { signal })
export const putSpaceMember = (spaceId: string, userId: string) =>
  request('PUT /api/spaces/{spaceId}/members/{userId}', { path: { spaceId, userId } })
export const removeSpaceMember = (spaceId: string, userId: string) =>
  request('DELETE /api/spaces/{spaceId}/members/{userId}', { path: { spaceId, userId } })
export const leaveSpace = (spaceId: string) =>
  request('DELETE /api/spaces/{spaceId}/membership', { path: { spaceId } })
export const listSpaceUserDirectory = (spaceId: string, signal?: AbortSignal) =>
  request('GET /api/spaces/{spaceId}/user-directory', { path: { spaceId } }, { signal })
export const listUsableEnvironments = (signal?: AbortSignal) =>
  request('GET /api/workbench/environments', {}, { signal })
export const browseHostDirectories = (spaceId: string, environmentId: string, body: HostDirectoryQuery, signal?: AbortSignal) =>
  request('POST /api/spaces/{spaceId}/environments/{environmentId}/directories', { path: { spaceId, environmentId }, body }, { signal })
export const listUsableAgents = (signal?: AbortSignal) =>
  request('GET /api/workbench/agents', {}, { signal })
