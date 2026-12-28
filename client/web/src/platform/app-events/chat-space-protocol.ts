import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { hasOnlyFields, isRecord } from '@/shared/lib/value'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { CANONICAL_DECIMAL } from '@/shared/lib/decimal'
import {
  hasExactFields,
  isUuidList,
  parseCursor,
} from './protocol-fields'

export type ChatSpaceTreeDelta = Pick<ChatSpaceTreeDTO, 'groups' | 'sessions'> & {
  fromCursor: string
  removedGroupIds: string[]
  removedSessionIds: string[]
}

export interface ValidatedChatSpaceTreeSnapshot {
  cursor: string
  data: ChatSpaceTreeDTO
}

export interface ValidatedChatSpaceTreeDelta {
  cursor: string
  data: ChatSpaceTreeDelta
}

export function validateChatSpaceTreeSnapshot(
  data: unknown,
  cursor: unknown,
): ValidatedChatSpaceTreeSnapshot | null {
  if (!isChatSpaceTree(data)) {
    return null
  }
  const parsedCursor = parseCursor(cursor)
  if (parsedCursor == null || parsedCursor !== data.treeVersion) {
    return null
  }
  return { cursor: parsedCursor, data }
}

export function validateChatSpaceTreeDelta(
  data: unknown,
  cursor: unknown,
): ValidatedChatSpaceTreeDelta | null {
  if (!isRecord(data) || !hasExactFields(data, ['fromCursor', 'groups', 'sessions', 'removedGroupIds', 'removedSessionIds'])) {
    return null
  }
  const parsedCursor = parseCursor(cursor)
  const fromCursor = parseCursor(data.fromCursor)
  const { removedGroupIds, removedSessionIds } = data
  const tree = { treeVersion: parsedCursor, groups: data.groups, sessions: data.sessions }
  if (
    parsedCursor == null
    || fromCursor == null
    || BigInt(parsedCursor) <= BigInt(fromCursor)
    || !isChatSpaceTree(tree)
    || !isUuidList(removedGroupIds)
    || !isUuidList(removedSessionIds)
  ) {
    return null
  }
  return {
    cursor: parsedCursor,
    data: { fromCursor, groups: tree.groups, sessions: tree.sessions, removedGroupIds, removedSessionIds },
  }
}

function isChatSpaceTree(value: unknown): value is ChatSpaceTreeDTO {
  if (!isRecord(value) || !hasExactFields(value, ['treeVersion', 'groups', 'sessions'])
    || typeof value.treeVersion !== 'string' || !CANONICAL_DECIMAL.test(value.treeVersion)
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
