/** 与后端 StudioAccountService.isValidPassword 一致：8–128 个字符且不能全是空白。 */
export function isValidPassword(value: string): boolean {
  return value.length >= 8 && value.length <= 128 && !/^\s*$/.test(value)
}
