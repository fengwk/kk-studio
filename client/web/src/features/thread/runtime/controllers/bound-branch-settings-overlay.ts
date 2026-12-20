/**
 * 精确比较非负十进制 version 字符串（后端经 Long.toString 生成，可能远超
 * Number.MAX_SAFE_INTEGER）。用 BigInt 避免 double 精度丢失导致回退误判。
 * 返回 -1 / 0 / 1。
 */
export function compareDecimalVersions(a: string, b: string): number {
  const bigA = BigInt(a)
  const bigB = BigInt(b)
  if (bigA < bigB) {
    return -1
  }
  if (bigA > bigB) {
    return 1
  }
  return 0
}
