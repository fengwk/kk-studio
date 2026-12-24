import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { hasOnlyFields, isRecord } from '@/shared/lib/value'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { CANONICAL_DECIMAL } from '@/shared/lib/decimal'
import {
  hasExactFields,
  isUuidList,
  parseCursor,
} from './protocol-fields'

export type ChatSpaceTreeDelta = Pick<ChatSpaceTreeDTO, 'groups' | 'items'> & {
  fromCursor: string
  removedGroupIds: string[]
  removedItemIds: string[]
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
  if (!isRecord(data) || !hasExactFields(data, ['fromCursor', 'groups', 'items', 'removedGroupIds', 'removedItemIds'])) {
    return null
  }
  const parsedCursor = parseCursor(cursor)
  const fromCursor = parseCursor(data.fromCursor)
  const { removedGroupIds, removedItemIds } = data
  const tree = { treeVersion: parsedCursor, groups: data.groups, items: data.items }
  if (
    parsedCursor == null
    || fromCursor == null
    || BigInt(parsedCursor) <= BigInt(fromCursor)
    || !isChatSpaceTree(tree)
    || !isUuidList(removedGroupIds)
    || !isUuidList(removedItemIds)
  ) {
    return null
  }
  return {
    cursor: parsedCursor,
    data: { fromCursor, groups: tree.groups, items: tree.items, removedGroupIds, removedItemIds },
  }
}

function isChatSpaceTree(value: unknown): value is ChatSpaceTreeDTO {
  if (!isRecord(value) || !hasExactFields(value, ['treeVersion', 'groups', 'items'])
    || typeof value.treeVersion !== 'string' || !CANONICAL_DECIMAL.test(value.treeVersion)
    || !Array.isArray(value.groups) || !Array.isArray(value.items)) {
    return false
  }
  return value.groups.every(group => isRecord(group)
    && hasOnlyFields(group, ['id', 'parentId', 'name', 'position'])
    && isCanonicalUuid(group.id)
    && (group.parentId == null || isCanonicalUuid(group.parentId))
    && typeof group.name === 'string'
    && Number.isSafeInteger(group.position))
    && value.items.every(item => isRecord(item)
      && hasOnlyFields(item, ['id', 'groupId', 'position', 'kind', 'harnessSessionId', 'canvasId', 'canvasTitle', 'sessionTitle', 'branches', 'environmentId', 'cwd', 'createdByUserId'])
      && isCanonicalUuid(item.id)
      && (item.groupId == null || isCanonicalUuid(item.groupId))
      && Number.isSafeInteger(item.position)
      && (item.kind === 'SESSION' || item.kind === 'CANVAS')
      && (item.harnessSessionId == null || isCanonicalUuid(item.harnessSessionId))
      && (item.canvasId == null || isCanonicalUuid(item.canvasId))
      && (item.canvasTitle == null || typeof item.canvasTitle === 'string')
      && (item.sessionTitle == null || typeof item.sessionTitle === 'string')
      && (item.branches == null || (Array.isArray(item.branches) && item.branches.every(branch =>
        isRecord(branch) && hasExactFields(branch, ['id', 'title'])
          && isCanonicalUuid(branch.id) && typeof branch.title === 'string')))
      && (item.environmentId == null || isCanonicalUuid(item.environmentId))
      && (item.cwd == null || typeof item.cwd === 'string')
      && isCanonicalUuid(item.createdByUserId))
}
