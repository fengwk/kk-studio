/** wire 上的十进制整数：`revision` 允许 0，`bindingEpoch` 必须为正。 */
export const CANONICAL_NON_NEGATIVE_DECIMAL = /^(0|[1-9][0-9]*)$/
export const CANONICAL_POSITIVE_DECIMAL = /^[1-9][0-9]*$/
const MAX_SIGNED_LONG_DECIMAL = '9223372036854775807'

/** 判断是否为不超过 signed 64-bit 上限的正 canonical 十进制字符串。 */
export function isCanonicalPositiveSigned64(value: unknown): value is string {
  if (typeof value !== 'string' || !CANONICAL_POSITIVE_DECIMAL.test(value)) {
    return false
  }
  return value.length < MAX_SIGNED_LONG_DECIMAL.length
    || (value.length === MAX_SIGNED_LONG_DECIMAL.length && value <= MAX_SIGNED_LONG_DECIMAL)
}

/** 任意十进制字符串比较；revision 允许 gap，不要求 +1。 */
export function compareDecimal(left: string, right: string): number {
  if (left.length !== right.length) {
    return left.length < right.length ? -1 : 1
  }
  return left < right ? -1 : left > right ? 1 : 0
}
