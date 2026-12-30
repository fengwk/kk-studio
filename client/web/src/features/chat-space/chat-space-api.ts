import { request } from '@/shared/api/client'
import type {
  ChatSpaceArchiveDTO,
  ChatSpaceCreateDTO,
  ChatSpacePatchDTO,
  ChatSpaceGroupCreateDTO,
  ChatSpaceGroupPatchDTO,
  ChatSpaceGroupPositionDTO,
  ChatSpaceSessionPositionDTO,
  ChatSpaceMemberRequestDTO,
  ChatSpaceSessionPatchDTO,
  ChatSpaceSessionCreateDTO,
  ChatSpaceMergeCreateDTO,
  HostDirectoryQuery,
} from '@/shared/api/generated/contracts'
import type { TreeDrop, TreeRow } from './resource-tree'

export const listChatSpaces = (signal?: AbortSignal) => request('GET /api/chat-spaces', {}, { signal })
export const createChatSpace = (body: ChatSpaceCreateDTO) => request('POST /api/chat-spaces', { body })
export const renameChatSpace = (spaceId: string, body: ChatSpacePatchDTO) =>
  request('PATCH /api/chat-spaces/{spaceId}', { path: { spaceId }, body })
export const setChatSpaceArchived = (spaceId: string, body: ChatSpaceArchiveDTO) =>
  request('PUT /api/chat-spaces/{spaceId}/archive', { path: { spaceId }, body })
export const listChatSpaceSchedules = (spaceId: string, signal?: AbortSignal) =>
  request('GET /api/chat-spaces/{spaceId}/schedules', { path: { spaceId } }, { signal })
export const getChatSpaceTree = (spaceId: string, signal?: AbortSignal) =>
  request('GET /api/chat-spaces/{spaceId}/tree', { path: { spaceId } }, { signal })

export const getThreadMerge = (spaceId: string, threadId: string, signal?: AbortSignal) =>
  request('GET /api/chat-spaces/{spaceId}/threads/{threadId}/workspace/merge', { path: { spaceId, threadId } }, { signal })

export const startThreadMerge = (spaceId: string, threadId: string, body: ChatSpaceMergeCreateDTO, idempotencyKey: string) =>
  request('POST /api/chat-spaces/{spaceId}/threads/{threadId}/workspace/merge', { path: { spaceId, threadId }, body }, { idempotencyKey })

export const createGroup = (spaceId: string, body: ChatSpaceGroupCreateDTO) =>
  request('POST /api/chat-spaces/{spaceId}/groups', { path: { spaceId }, body })
export const createChatSpaceSession = (spaceId: string, body: ChatSpaceSessionCreateDTO, idempotencyKey: string) =>
  request('POST /api/chat-spaces/{spaceId}/sessions', { path: { spaceId }, body }, { idempotencyKey })

export async function renameTreeRow(spaceId: string, row: TreeRow, name: string, expectedName: string) {
  if (row.kind === 'folder') {
    const body: ChatSpaceGroupPatchDTO = { name, expectedName }
    return request('PATCH /api/chat-spaces/{spaceId}/groups/{groupId}', {
      path: { spaceId, groupId: row.id }, body,
    })
  }
  if (row.kind === 'session') {
    const body: ChatSpaceSessionPatchDTO = { title: name, expectedTitle: expectedName }
    return request('PATCH /api/chat-spaces/{spaceId}/sessions/{id}', {
      path: { spaceId, id: row.id }, body,
    })
  }
  throw new Error('This directory item cannot be renamed yet')
}

export function moveTreeRow(spaceId: string, row: TreeRow, drop: TreeDrop) {
  const anchor = { beforeId: drop.beforeId ?? undefined, afterId: drop.afterId }
  if (row.kind === 'folder') {
    const body: ChatSpaceGroupPositionDTO = { parentId: drop.parentId, expectedParentId: row.parentId, ...anchor }
    return request('PUT /api/chat-spaces/{spaceId}/groups/{groupId}/position', {
      path: { spaceId, groupId: row.id }, body,
    })
  }
  if (row.kind === 'session') {
    const body: ChatSpaceSessionPositionDTO = { groupId: drop.parentId, expectedGroupId: row.parentId, ...anchor }
    return request('PUT /api/chat-spaces/{spaceId}/sessions/{id}/position', {
      path: { spaceId, id: row.id }, body,
    })
  }
  throw new Error('This directory item cannot be moved yet')
}

export type TreeDeletion = { kind: 'folder' | 'session'; id: string; parentId: string | null }

export function deleteTreeRow(spaceId: string, deletion: TreeDeletion) {
  if (deletion.kind === 'folder') {
    return request('DELETE /api/chat-spaces/{spaceId}/groups/{groupId}', {
      path: { spaceId, groupId: deletion.id },
    })
  }
  if (deletion.kind === 'session') {
    return request('DELETE /api/chat-spaces/{spaceId}/sessions/{id}', {
      path: { spaceId, id: deletion.id }, query: { expectedGroupId: deletion.parentId ?? 'root' },
    })
  }
  throw new Error('This directory item cannot be deleted yet')
}

export const listChatSpaceMembers = (spaceId: string, signal?: AbortSignal) =>
  request('GET /api/chat-spaces/{spaceId}/members', { path: { spaceId } }, { signal })
export const putChatSpaceMember = (spaceId: string, userId: string, body: ChatSpaceMemberRequestDTO) =>
  request('PUT /api/chat-spaces/{spaceId}/members/{userId}', { path: { spaceId, userId }, body })
export const removeChatSpaceMember = (spaceId: string, userId: string) =>
  request('DELETE /api/chat-spaces/{spaceId}/members/{userId}', { path: { spaceId, userId } })
export const leaveChatSpace = (spaceId: string) =>
  request('DELETE /api/chat-spaces/{spaceId}/membership', { path: { spaceId } })
export const listChatSpaceUserDirectory = (spaceId: string, signal?: AbortSignal) =>
  request('GET /api/chat-spaces/{spaceId}/user-directory', { path: { spaceId } }, { signal })
export const listChatSpaceEnvironments = (spaceId: string, signal?: AbortSignal) =>
  request('GET /api/chat-spaces/{spaceId}/environments', { path: { spaceId } }, { signal })
export const browseHostDirectories = (spaceId: string, environmentId: string, body: HostDirectoryQuery, signal?: AbortSignal) =>
  request('POST /api/chat-spaces/{spaceId}/environments/{environmentId}/directories', { path: { spaceId, environmentId }, body }, { signal })
export const listChatSpaceAgents = (spaceId: string, signal?: AbortSignal) =>
  request('GET /api/chat-spaces/{spaceId}/agents', { path: { spaceId } }, { signal })
export const shareChatSpaceEnvironment = (spaceId: string, id: string) =>
  request('PUT /api/chat-spaces/{spaceId}/environments/{id}', { path: { spaceId, id } })
export const unshareChatSpaceEnvironment = (spaceId: string, id: string) =>
  request('DELETE /api/chat-spaces/{spaceId}/environments/{id}', { path: { spaceId, id } })
export const shareChatSpaceAgent = (spaceId: string, id: string) =>
  request('PUT /api/chat-spaces/{spaceId}/agents/{id}', { path: { spaceId, id } })
export const unshareChatSpaceAgent = (spaceId: string, id: string) =>
  request('DELETE /api/chat-spaces/{spaceId}/agents/{id}', { path: { spaceId, id } })

export const listTrash = (spaceId: string, from: string | undefined, signal: AbortSignal) =>
  request('GET /api/chat-spaces/{spaceId}/trash', { path: { spaceId }, query: { from, limit: 21 } }, { signal })
export const restoreSession = (spaceId: string, id: string, parentId: string | null) =>
  request('POST /api/chat-spaces/{spaceId}/trash/{id}/restore', { path: { spaceId, id }, body: { parentId } })
export const previewDeletion = (spaceId: string, id: string) =>
  request('POST /api/chat-spaces/{spaceId}/trash/{id}/delete-confirmation', { path: { spaceId, id } })
export const purgeSession = (spaceId: string, id: string, trashConfirmation: string) =>
  request('DELETE /api/chat-spaces/{spaceId}/trash/{id}', { path: { spaceId, id } }, { trashConfirmation })
