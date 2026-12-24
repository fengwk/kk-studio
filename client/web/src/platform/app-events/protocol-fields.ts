import { hasExactKeys, isRecord } from '@/shared/lib/value'
import { isCanonicalUuid } from '@/shared/lib/uuid'

/** canonical 非负十进制字符串：'0' 或非零开头，无前导零、无符号、无空白。 */
export const CANONICAL_DECIMAL = /^(0|[1-9][0-9]*)$/

/** 只允许声明过的字段；多余/未知字段拒绝。 */
export function hasOnlyFields(
  value: Record<string, unknown>,
  fields: readonly string[],
): boolean {
  return Object.keys(value).every((key) => fields.includes(key))
}

export function hasExactFields(value: unknown, fields: readonly string[]): boolean {
  return (
    isRecord(value) && hasExactKeys(value, fields)
  )
}

export function isUuidList(value: unknown): value is string[] {
  return Array.isArray(value) && value.every(isCanonicalUuid) && new Set(value).size === value.length
}

export function isTreeCursor(value: unknown): value is string {
  return typeof value === 'string' && /^[0-9a-f]{64}$/.test(value)
}

export function parseCursor(value: unknown): string | null {
  return typeof value === 'string' && CANONICAL_DECIMAL.test(value) ? value : null
}
