import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { hasOnlyFields, isRecord } from '@/shared/lib/value'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { hasExactFields, isUuidList } from './protocol-fields'

export type ChatSpaceTreeSnapshot = Pick<ChatSpaceTreeDTO, 'groups' | 'sessions'>
export type ChatSpaceTreeDelta = ChatSpaceTreeSnapshot & {
  removedGroupIds: string[]
  removedSessionIds: string[]
}

export function isChatSpaceTreeDelta(data: unknown): data is ChatSpaceTreeDelta {
  return isRecord(data)
    && hasExactFields(data, ['groups', 'sessions', 'removedGroupIds', 'removedSessionIds'])
    && isChatSpaceTreeSnapshot({ groups: data.groups, sessions: data.sessions })
    && isUuidList(data.removedGroupIds)
    && isUuidList(data.removedSessionIds)
}

export function isChatSpaceTreeSnapshot(value: unknown): value is ChatSpaceTreeSnapshot {
  if (!isRecord(value) || !hasExactFields(value, ['groups', 'sessions'])
    || !Array.isArray(value.groups) || !Array.isArray(value.sessions)) {
    return false
  }
  return value.groups.every(group => isRecord(group)
    && hasOnlyFields(group, ['id', 'parentId', 'name', 'position'])
    && isCanonicalUuid(group.id)
    && (group.parentId == null || isCanonicalUuid(group.parentId))
    && typeof group.name === 'string'
    && Number.isSafeInteger(group.position))
    && value.sessions.every(item => isRecord(item)
      && hasOnlyFields(item, ['id', 'groupId', 'position', 'title', 'threads', 'environmentId', 'workspaceMode', 'cwd', 'createdByUserId'])
      && isCanonicalUuid(item.id)
      && (item.groupId == null || isCanonicalUuid(item.groupId))
      && Number.isSafeInteger(item.position)
      && typeof item.title === 'string'
      && (Array.isArray(item.threads) && item.threads.every(thread =>
        isRecord(thread) && hasExactFields(thread, ['id', 'title', 'cwd'])
          && isCanonicalUuid(thread.id) && typeof thread.title === 'string' && typeof thread.cwd === 'string'))
      && isCanonicalUuid(item.environmentId)
      && ((item.workspaceMode === 'MANAGED' && item.cwd == null)
        || (item.workspaceMode === 'EXISTING' && typeof item.cwd === 'string' && item.cwd.length > 0))
      && isCanonicalUuid(item.createdByUserId))
}
