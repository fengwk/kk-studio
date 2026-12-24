export function stringifyJson(value: unknown): string {
  if (typeof value === 'string') {
    return value
  }
  if (value == null) {
    return ''
  }
  if (typeof value === 'object') {
    try {
      return JSON.stringify(value)
    } catch {
      return ''
    }
  }
  return String(value)
}

/** 严格遵循 Java `nullableText` 语义：只接受 string 或 null（undefined 视为格式错误）。 */
export function nullableString(value: unknown): string | null | undefined {
  if (typeof value === 'string' || value == null) {
    return value as string | null
  }
  return undefined
}

export function isPositiveInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0
}
