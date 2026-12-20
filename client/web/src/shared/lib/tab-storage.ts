import { utf8ByteLength } from '@/shared/lib/value'

export type TabStorageArea = Pick<Storage, 'getItem' | 'setItem'>

export const TAB_STATE_MAX_BYTES = 64 * 1024
export const TAB_SESSION_PREFIX = 'kk-studio.tab-state:'

function parseTabSnapshot<T>(raw: string | null, parse: (value: unknown) => T | null): T | null {
  if (raw == null || utf8ByteLength(raw) > TAB_STATE_MAX_BYTES) return null
  try {
    return parse(JSON.parse(raw) as unknown)
  } catch {
    return null
  }
}

export function serializeTabSnapshot<T>(value: unknown, parse: (value: unknown) => T | null): string | null {
  const raw = JSON.stringify(value)
  return parseTabSnapshot(raw, parse) == null ? null : raw
}

export function writeTabSnapshot(storage: TabStorageArea | null, key: string, value: string | null): boolean {
  if (storage == null || value == null) return false
  try {
    storage.setItem(key, value)
    return true
  } catch {
    return false
  }
}
