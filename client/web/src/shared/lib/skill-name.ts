export const MAX_AGENT_SKILLS = 128
export const MAX_SKILL_NAME_CODE_POINTS = 128

export function codePointLength(value: string): number {
  return Array.from(value).length
}

/** Controls and line/paragraph separators are rejected; internal spaces and Unicode stay intact. */
export function hasControlOrLinebreak(value: string): boolean {
  return /[\p{Cc}\p{Zl}\p{Zp}]/u.test(value)
}

/** Stable Unicode code point order, independent of browser locale. */
export function compareCodePoints(left: string, right: string): number {
  const a = Array.from(left)
  const b = Array.from(right)
  const length = Math.min(a.length, b.length)
  for (let index = 0; index < length; index += 1) {
    const leftCodePoint = a[index]!.codePointAt(0)!
    const rightCodePoint = b[index]!.codePointAt(0)!
    if (leftCodePoint !== rightCodePoint) {
      return leftCodePoint - rightCodePoint
    }
  }
  return a.length - b.length
}
