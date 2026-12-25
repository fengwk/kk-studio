/**
 * 协议的可空文本字段必须显式给出 string 或 null；缺失字段读作 undefined，
 * 与非字符串一样返回 undefined 表示格式错误。
 */
export function nullableString(value: unknown): string | null | undefined {
  if (typeof value === 'string') {
    return value
  }
  if (value === null) {
    return null
  }
  return undefined
}

export function isPositiveInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0
}
