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
