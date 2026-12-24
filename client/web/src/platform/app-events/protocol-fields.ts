import { hasExactKeys, isRecord } from '@/shared/lib/value'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { isCanonicalDecimal } from '@/shared/lib/decimal'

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
  return isCanonicalDecimal(value) ? value : null
}
