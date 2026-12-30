import type { SpaceTreeDTO } from '@/shared/api/generated/contracts'
import { hasOnlyFields, isRecord } from '@/shared/lib/value'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { hasExactFields, isBusinessIdList } from './protocol-fields'

export type SpaceTreeSnapshot = Pick<SpaceTreeDTO, 'folders' | 'sessions'>
export type SpaceTreeDelta = SpaceTreeSnapshot & {
  removedFolderIds: string[]
  removedSessionIds: string[]
}

export function isSpaceTreeDelta(data: unknown): data is SpaceTreeDelta {
  return isRecord(data)
    && hasExactFields(data, ['folders', 'sessions', 'removedFolderIds', 'removedSessionIds'])
    && isSpaceTreeSnapshot({ folders: data.folders, sessions: data.sessions })
    && isBusinessIdList(data.removedFolderIds)
    && isBusinessIdList(data.removedSessionIds)
}

export function isSpaceTreeSnapshot(value: unknown): value is SpaceTreeSnapshot {
  if (!isRecord(value) || !hasExactFields(value, ['folders', 'sessions'])
    || !Array.isArray(value.folders) || !Array.isArray(value.sessions)) {
    return false
  }
  return value.folders.every(group => isRecord(group)
    && hasOnlyFields(group, ['id', 'parentId', 'name', 'position'])
    && isCanonicalPositiveSigned64(group.id)
    && (group.parentId == null || isCanonicalPositiveSigned64(group.parentId))
    && typeof group.name === 'string'
    && Number.isSafeInteger(group.position))
    && value.sessions.every(item => isRecord(item)
      && hasOnlyFields(item, ['id', 'folderId', 'position', 'title', 'threads', 'environmentId', 'workspaceMode', 'cwd', 'createdByUserId'])
      && isCanonicalPositiveSigned64(item.id)
      && (item.folderId == null || isCanonicalPositiveSigned64(item.folderId))
      && Number.isSafeInteger(item.position)
      && typeof item.title === 'string'
      && (Array.isArray(item.threads) && item.threads.every(thread =>
        isRecord(thread) && hasExactFields(thread, ['id', 'title', 'cwd', 'headEntryId', 'canCompare'])
          && isCanonicalPositiveSigned64(thread.headEntryId) && typeof thread.canCompare === 'boolean'
          && isCanonicalPositiveSigned64(thread.id) && typeof thread.title === 'string' && typeof thread.cwd === 'string'))
      && isCanonicalPositiveSigned64(item.environmentId)
      && ((item.workspaceMode === 'MANAGED' && item.cwd == null)
        || (item.workspaceMode === 'EXISTING' && typeof item.cwd === 'string' && item.cwd.length > 0))
      && isCanonicalPositiveSigned64(item.createdByUserId))
}
