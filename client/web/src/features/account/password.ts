/** 与后端 StudioAccountService.isValidPassword 一致：8–128 个字符且不能全是空白。 */
export function isValidPassword(value: string): boolean {
  if (value.length < 8 || value.length > 128) return false
  // Java Character.isWhitespace：控制空白及 Unicode 分隔符，不含三种不间断空格。
  for (const char of value) {
    const code = char.charCodeAt(0)
    if ((code >= 9 && code <= 13) || (code >= 0x1c && code <= 0x1f)) continue
    if (!/\p{Z}/u.test(char) || /[\u00a0\u2007\u202f]/.test(char)) return true
  }
  return false
}
