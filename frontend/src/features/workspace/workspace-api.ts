import { request } from '@/shared/api/client'
import type {
  ChatSpaceArchiveDTO,
  ChatSpaceCreateDTO,
  ChatSpacePatchDTO,
  ChatSpaceCanvasCreateDTO,
  ChatSpaceCanvasPatchDTO,
  ChatSpaceGroupCreateDTO,
  ChatSpaceGroupPatchDTO,
  ChatSpaceGroupPositionDTO,
  ChatSpaceItemPositionDTO,
  ChatSpaceMemberRequestDTO,
  ChatSpaceTreeDTO,
  ScheduleDraftDTO,
  SchedulePatchDTO,
  SchedulePreviewRequestDTO,
} from '@/shared/api/generated/contracts'
import type { TreeDrop, TreeRow } from './resource-tree'

export const listChatSpaces = (signal?: AbortSignal) => request('GET /api/chat-spaces', {}, { signal })
export const createChatSpace = (body: ChatSpaceCreateDTO) => request('POST /api/chat-spaces', { body })
export const renameChatSpace = (spaceId: string, body: ChatSpacePatchDTO) =>
  request('PATCH /api/chat-spaces/{spaceId}', { path: { spaceId }, body })
export const setChatSpaceArchived = (spaceId: string, body: ChatSpaceArchiveDTO) =>
  request('PUT /api/chat-spaces/{spaceId}/archive', { path: { spaceId }, body })
export const getChatSpaceTree = (spaceId: string, signal?: AbortSignal) =>
  request('GET /api/chat-spaces/{spaceId}/tree', { path: { spaceId } }, { signal })

export const createGroup = (spaceId: string, body: ChatSpaceGroupCreateDTO) =>
  request('POST /api/chat-spaces/{spaceId}/groups', { path: { spaceId }, body })
export const createCanvas = (spaceId: string, body: ChatSpaceCanvasCreateDTO, idempotencyKey: string) =>
  request('POST /api/chat-spaces/{spaceId}/canvases', { path: { spaceId }, body }, { idempotencyKey })

export async function renameTreeRow(spaceId: string, row: TreeRow, name: string, treeVersion: string) {
  if (row.kind === 'folder') {
    const body: ChatSpaceGroupPatchDTO = { name, expectedTreeVersion: treeVersion }
    return request('PATCH /api/chat-spaces/{spaceId}/groups/{groupId}', {
      path: { spaceId, groupId: row.id }, body,
    })
  }
  if (row.kind === 'canvas') {
    const expectedRevision = await readCanvasRevision(row.id)
    const body: ChatSpaceCanvasPatchDTO = { title: name, expectedTreeVersion: treeVersion, expectedRevision }
    return request('PATCH /api/chat-spaces/{spaceId}/canvases/{id}', {
      path: { spaceId, id: row.id }, body,
    })
  }
  throw new Error('This directory item cannot be renamed yet')
}

export function moveTreeRow(spaceId: string, row: TreeRow, drop: TreeDrop, tree: ChatSpaceTreeDTO,
  index: ReadonlyMap<string, TreeRow>) {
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
  if ((row.kind === 'canvas' || row.kind === 'session') && row.itemId) {
    const siblings = tree.items.filter(item => (item.groupId ?? null) === drop.parentId && item.id !== row.itemId)
      .sort((a, b) => a.position - b.position)
    const beforeItem = drop.beforeId ? index.get(drop.beforeId)?.itemId : undefined
    const position = drop.beforeId ? siblings.findIndex(sibling => sibling.id === beforeItem) : siblings.length
    const body: ChatSpaceItemPositionDTO = { groupId: drop.parentId, position, expectedTreeVersion }
    return request('PUT /api/chat-spaces/{spaceId}/items/{id}/position', {
      path: { spaceId, id: row.itemId }, body,
    })
  }
  throw new Error('This directory item cannot be moved yet')
}

/** Read before displaying the confirmation, so later Canvas edits cannot be deleted silently. */
export async function readCanvasRevision(canvasId: string, signal?: AbortSignal) {
  const snapshot = await request('GET /api/canvas/canvases/{canvasId}', { path: { canvasId } }, { signal })
  return snapshot.document.revision
}

export type TreeDeletion = { kind: 'folder' | 'session'; id: string; expectedTreeVersion: string }
  | { kind: 'thread'; id: string; expectedTreeVersion: string; expectedVersion: string }
  | { kind: 'canvas'; id: string; expectedTreeVersion: string; expectedRevision: string }

export function deleteTreeRow(spaceId: string, deletion: TreeDeletion, itemId?: string) {
  if (deletion.kind === 'folder') {
    return request('DELETE /api/chat-spaces/{spaceId}/groups/{groupId}', {
      path: { spaceId, groupId: deletion.id }, query: { expectedTreeVersion: deletion.expectedTreeVersion },
    })
  }
  if (deletion.kind === 'canvas' && itemId) {
    return request('DELETE /api/chat-spaces/{spaceId}/canvases/{id}', {
      path: { spaceId, id: deletion.id },
      query: { expectedTreeVersion: deletion.expectedTreeVersion, expectedRevision: deletion.expectedRevision },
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

// Session and schedule operations remain on the legacy API until P2c supplies ChatSpace endpoints.
export const getThreadPlacement = (workspaceId: string, id: string, signal?: AbortSignal) =>
  request('GET /api/workspaces/{workspaceId}/threads/{id}', { path: { workspaceId, id } }, { signal })
export const listSchedules = (workspaceId: string, signal?: AbortSignal) =>
  request('GET /api/workspaces/{workspaceId}/schedules', { path: { workspaceId } }, { signal })
export const previewSchedule = (workspaceId: string, body: SchedulePreviewRequestDTO, signal?: AbortSignal) =>
  request('POST /api/workspaces/{workspaceId}/schedules/preview', { path: { workspaceId }, body }, { signal })
export const createSchedule = (workspaceId: string, body: ScheduleDraftDTO, idempotencyKey: string) =>
  request('POST /api/workspaces/{workspaceId}/schedules', { path: { workspaceId }, body }, { idempotencyKey })
export const patchSchedule = (workspaceId: string, id: string, body: SchedulePatchDTO) =>
  request('PATCH /api/workspaces/{workspaceId}/schedules/{id}', { path: { workspaceId, id }, body })
export const deleteSchedule = (workspaceId: string, id: string, expectedVersion: string) =>
  request('DELETE /api/workspaces/{workspaceId}/schedules/{id}', { path: { workspaceId, id }, query: { expectedVersion } })
export const runScheduleNow = (workspaceId: string, id: string, idempotencyKey: string) =>
  request('POST /api/workspaces/{workspaceId}/schedules/{id}/runs', { path: { workspaceId, id } }, { idempotencyKey })
export const listScheduleRuns = (workspaceId: string, id: string, before: string | null, signal?: AbortSignal) =>
  request('GET /api/workspaces/{workspaceId}/schedules/{id}/runs', {
    path: { workspaceId, id }, query: before ? { before } : undefined,
  }, { signal })
export const listAgentSummaries = (signal?: AbortSignal) =>
  request('GET /api/platform/agent-summaries', {}, { signal })
export const getThreadEntriesSnapshot = (threadId: string, signal?: AbortSignal) =>
  request('GET /api/harness/threads/{threadId}', { path: { threadId } }, { signal })
