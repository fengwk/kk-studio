import { request } from '@/shared/api/client'
import type {
  CanvasCreateDTO,
  FolderCreateDTO,
  ScheduleDraftDTO,
  SchedulePatchDTO,
  SchedulePreviewRequestDTO,
} from '@/shared/api/generated/contracts'
import type { TreeDrop, TreeRow } from './resource-tree'

export const listWorkspaces = (signal?: AbortSignal) => request('GET /api/workspaces', {}, { signal })
export const getWorkspaceTree = (workspaceId: string, signal?: AbortSignal) =>
  request('GET /api/workspaces/{workspaceId}/tree', { path: { workspaceId } }, { signal })
export const getThreadPlacement = (workspaceId: string, id: string, signal?: AbortSignal) =>
  request('GET /api/workspaces/{workspaceId}/threads/{id}', { path: { workspaceId, id } }, { signal })
export const createFolder = (workspaceId: string, body: FolderCreateDTO, idempotencyKey: string) =>
  request('POST /api/workspaces/{workspaceId}/folders', { path: { workspaceId }, body }, { idempotencyKey })
export const createCanvas = (workspaceId: string, body: CanvasCreateDTO, idempotencyKey: string) =>
  request('POST /api/workspaces/{workspaceId}/canvases', { path: { workspaceId }, body }, { idempotencyKey })

export function renameTreeRow(workspaceId: string, row: TreeRow, name: string) {
  const { id } = row
  switch (row.kind) {
    case 'folder': return request('PATCH /api/workspaces/{workspaceId}/folders/{folderId}', {
      path: { workspaceId, folderId: id }, body: { name },
    })
    case 'thread': return request('PATCH /api/workspaces/{workspaceId}/threads/{id}', {
      path: { workspaceId, id }, body: { title: name, expectedVersion: row.thread.version },
    })
    case 'canvas':
    case 'session': return request('PATCH /api/workspaces/{workspaceId}/resources/{kind}/{id}', {
      path: { workspaceId, kind: row.kind === 'session' ? 'SESSION' : 'CANVAS', id }, body: { title: name },
    })
  }
}

export function moveTreeRow(workspaceId: string, row: TreeRow, drop: TreeDrop, expectedTreeVersion: string) {
  const { id } = row
  const { parentId, beforeId } = drop
  switch (row.kind) {
    case 'folder': return request('PATCH /api/workspaces/{workspaceId}/folders/{folderId}', {
      path: { workspaceId, folderId: id }, body: { parentId, beforeId, expectedTreeVersion },
    })
    case 'canvas':
    case 'session': return request('PATCH /api/workspaces/{workspaceId}/resources/{kind}/{id}', {
      path: { workspaceId, kind: row.kind === 'session' ? 'SESSION' : 'CANVAS', id },
      body: { folderId: parentId, beforeId, expectedTreeVersion },
    })
    case 'thread': throw new Error('Threads cannot be moved')
  }
}

/** Read before displaying the confirmation, so later Canvas edits cannot be deleted silently. */
export async function readCanvasRevision(canvasId: string, signal?: AbortSignal) {
  const snapshot = await request('GET /api/canvas/canvases/{canvasId}', { path: { canvasId } }, { signal })
  return snapshot.document.revision
}

export type TreeDeletion =
  | { kind: 'folder' | 'session'; id: string; expectedTreeVersion: string }
  | { kind: 'thread'; id: string; expectedTreeVersion: string; expectedVersion: string }
  | { kind: 'canvas'; id: string; expectedTreeVersion: string; expectedRevision: string }

export function deleteTreeRow(workspaceId: string, deletion: TreeDeletion) {
  const { id, expectedTreeVersion } = deletion
  switch (deletion.kind) {
    case 'folder': return request('DELETE /api/workspaces/{workspaceId}/folders/{folderId}', {
      path: { workspaceId, folderId: id }, query: { expectedTreeVersion },
    })
    case 'session': return request('DELETE /api/workspaces/{workspaceId}/sessions/{id}', {
      path: { workspaceId, id }, query: { expectedTreeVersion },
    })
    case 'thread': return request('DELETE /api/workspaces/{workspaceId}/threads/{id}', {
      path: { workspaceId, id }, query: { expectedTreeVersion, expectedVersion: deletion.expectedVersion },
    })
    case 'canvas': return request('DELETE /api/workspaces/{workspaceId}/canvases/{canvasId}', {
      path: { workspaceId, canvasId: id }, query: { expectedTreeVersion, expectedRevision: deletion.expectedRevision },
    })
  }
}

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
    path: { workspaceId, id },
    query: before ? { before } : undefined,
  }, { signal })

export const listAgentSummaries = (signal?: AbortSignal) =>
  request('GET /api/platform/agent-summaries', {}, { signal })

export const getThreadEntriesSnapshot = (threadId: string, signal?: AbortSignal) =>
  request('GET /api/harness/threads/{threadId}', { path: { threadId } }, { signal })
