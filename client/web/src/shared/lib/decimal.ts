/** canonical 非负十进制字符串：'0' 或非零开头，无前导零、无符号、无空白。 */
export const CANONICAL_DECIMAL = /^(0|[1-9][0-9]*)$/

/** canonical 正十进制字符串。 */
export const CANONICAL_POSITIVE_DECIMAL = /^[1-9][0-9]*$/

const MAX_SIGNED_LONG_DECIMAL = '9223372036854775807'

function withinSignedLong(value: string): boolean {
  return value.length < MAX_SIGNED_LONG_DECIMAL.length
    || (value.length === MAX_SIGNED_LONG_DECIMAL.length && value <= MAX_SIGNED_LONG_DECIMAL)
}

/**
 * 比较两个 canonical 非负十进制字符串（版本、修订号、序号）：先比长度，同长再比字典序，
 * 因此不受 Number 精度限制。输入由生成契约、协议解码或 codec 保证为 canonical。
 */
export function compareDecimal(left: string, right: string): -1 | 0 | 1 {
  if (left === right) {
    return 0
  }
  if (left.length !== right.length) {
    return left.length < right.length ? -1 : 1
  }
  return left < right ? -1 : 1
}

export function isCanonicalDecimal(value: unknown): value is string {
  return typeof value === 'string' && CANONICAL_DECIMAL.test(value)
}

/** 判断是否为不超过 signed 64-bit 上限的非负 canonical 十进制字符串。 */
export function isCanonicalNonNegativeSigned64(value: unknown): value is string {
  return isCanonicalDecimal(value) && withinSignedLong(value)
}

/** 判断是否为不超过 signed 64-bit 上限的正 canonical 十进制字符串。 */
export function isCanonicalPositiveSigned64(value: unknown): value is string {
  return typeof value === 'string' && CANONICAL_POSITIVE_DECIMAL.test(value) && withinSignedLong(value)
}
