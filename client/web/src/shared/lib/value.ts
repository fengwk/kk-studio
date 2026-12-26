export function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

export function hasExactKeys(value: Record<string, unknown>, expected: readonly string[]): boolean {
  const keys = Object.keys(value)
  return keys.length === expected.length && keys.every((key) => expected.includes(key))
}

/** 只允许声明过的字段；多余/未知字段拒绝。 */
export function hasOnlyFields(value: Record<string, unknown>, fields: readonly string[]): boolean {
  return Object.keys(value).every((key) => fields.includes(key))
}

export function nonBlank(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0
}

/** 严格遵循 Java `nullableText` 语义：string 必须非空白，或 null。 */
export function isNullableText(value: unknown): value is string | null {
  return value === null || nonBlank(value)
}

export function getString(value: unknown): string {
  return typeof value === 'string' ? value : ''
}

/** JSON 内容的展示文本：字符串原样返回，null/undefined 为空，对象/数组安全序列化。 */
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

export function isFiniteNumber(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value)
}

export function isNonNegativeSafeInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
}

const encoder = new TextEncoder()

export function utf8ByteLength(value: string): number {
  return encoder.encode(value).length
}

const MAX_IDE_DIRECTORY_CODE_POINTS = 4096

/** 与服务端 IdeOpenIntent.requireDirectory 对齐：非空白、合法 Unicode、最多 4096 码点、无 C0/DEL/C1 控制字符。 */
export function isValidIdeDirectory(value: unknown): value is string {
  if (typeof value !== 'string' || value.trim().length === 0) {
    return false
  }
  let codePoints = 0
  for (const char of value) {
    codePoints += 1
    if (codePoints > MAX_IDE_DIRECTORY_CODE_POINTS) {
      return false
    }
    const cp = char.codePointAt(0) ?? 0
    if (cp <= 0x1f || (cp >= 0x7f && cp <= 0x9f) || (cp >= 0xd800 && cp <= 0xdfff)) {
      return false
    }
  }
  return true
}
