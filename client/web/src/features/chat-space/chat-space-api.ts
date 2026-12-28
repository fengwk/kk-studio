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
  ChatSpaceTreeDTO,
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

export async function renameTreeRow(spaceId: string, row: TreeRow, name: string, treeVersion: string) {
  if (row.kind === 'folder') {
    const body: ChatSpaceGroupPatchDTO = { name, expectedTreeVersion: treeVersion }
    return request('PATCH /api/chat-spaces/{spaceId}/groups/{groupId}', {
      path: { spaceId, groupId: row.id }, body,
    })
  }
  if (row.kind === 'session') {
    const body: ChatSpaceSessionPatchDTO = { title: name, expectedTreeVersion: treeVersion }
    return request('PATCH /api/chat-spaces/{spaceId}/sessions/{id}', {
      path: { spaceId, id: row.id }, body,
    })
  }
  throw new Error('This directory item cannot be renamed yet')
}

export function moveTreeRow(spaceId: string, row: TreeRow, drop: TreeDrop, tree: ChatSpaceTreeDTO) {
  const expectedTreeVersion = tree.treeVersion
  if (row.kind === 'folder') {
    const siblings = tree.groups.filter(group => (group.parentId ?? null) === drop.parentId && group.id !== row.id)
      .sort((a, b) => a.position - b.position)
    const position = drop.beforeId ? siblings.findIndex(sibling => sibling.id === drop.beforeId) : siblings.length
    const body: ChatSpaceGroupPositionDTO = { parentId: drop.parentId, position, expectedTreeVersion }
    return request('PUT /api/chat-spaces/{spaceId}/groups/{groupId}/position', {
      path: { spaceId, groupId: row.id }, body,
    })
  }
  if (row.kind === 'session') {
    const siblings = tree.sessions.filter(item => (item.groupId ?? null) === drop.parentId && item.id !== row.id)
      .sort((a, b) => a.position - b.position)
    const position = drop.beforeId ? siblings.findIndex(sibling => sibling.id === drop.beforeId) : siblings.length
    const body: ChatSpaceSessionPositionDTO = { groupId: drop.parentId, position, expectedTreeVersion }
    return request('PUT /api/chat-spaces/{spaceId}/sessions/{id}/position', {
      path: { spaceId, id: row.id }, body,
    })
  }
  throw new Error('This directory item cannot be moved yet')
}

export type TreeDeletion = { kind: 'folder' | 'session'; id: string; expectedTreeVersion: string }

export function deleteTreeRow(spaceId: string, deletion: TreeDeletion) {
  if (deletion.kind === 'folder') {
    return request('DELETE /api/chat-spaces/{spaceId}/groups/{groupId}', {
      path: { spaceId, groupId: deletion.id }, query: { expectedTreeVersion: deletion.expectedTreeVersion },
    })
  }
  if (deletion.kind === 'session') {
    return request('DELETE /api/chat-spaces/{spaceId}/sessions/{id}', {
      path: { spaceId, id: deletion.id }, query: { expectedTreeVersion: deletion.expectedTreeVersion },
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
