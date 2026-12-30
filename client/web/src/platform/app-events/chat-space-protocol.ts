import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { hasOnlyFields, isRecord } from '@/shared/lib/value'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { hasExactFields, isBusinessIdList } from './protocol-fields'

export type ChatSpaceTreeSnapshot = Pick<ChatSpaceTreeDTO, 'groups' | 'sessions'>
export type ChatSpaceTreeDelta = ChatSpaceTreeSnapshot & {
  removedGroupIds: string[]
  removedSessionIds: string[]
}

export function isChatSpaceTreeDelta(data: unknown): data is ChatSpaceTreeDelta {
  return isRecord(data)
    && hasExactFields(data, ['groups', 'sessions', 'removedGroupIds', 'removedSessionIds'])
    && isChatSpaceTreeSnapshot({ groups: data.groups, sessions: data.sessions })
    && isBusinessIdList(data.removedGroupIds)
    && isBusinessIdList(data.removedSessionIds)
}

export function isChatSpaceTreeSnapshot(value: unknown): value is ChatSpaceTreeSnapshot {
  if (!isRecord(value) || !hasExactFields(value, ['groups', 'sessions'])
    || !Array.isArray(value.groups) || !Array.isArray(value.sessions)) {
    return false
  }
  return value.groups.every(group => isRecord(group)
    && hasOnlyFields(group, ['id', 'parentId', 'name', 'position'])
    && isCanonicalPositiveSigned64(group.id)
    && (group.parentId == null || isCanonicalPositiveSigned64(group.parentId))
    && typeof group.name === 'string'
    && Number.isSafeInteger(group.position))
    && value.sessions.every(item => isRecord(item)
      && hasOnlyFields(item, ['id', 'groupId', 'position', 'title', 'threads', 'environmentId', 'workspaceMode', 'cwd', 'createdByUserId'])
      && isCanonicalPositiveSigned64(item.id)
      && (item.groupId == null || isCanonicalPositiveSigned64(item.groupId))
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
