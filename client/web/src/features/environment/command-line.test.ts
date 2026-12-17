import { expect, it } from 'vitest'
import { formatCommandLine, splitCommandLine } from './command-line'

it('joins adjacent quoted segments and preserves literal paths and empty arguments', () => {
  expect(splitCommandLine(`  a" b"'c'\tC:\\tools\\gopls.exe '' `)).toEqual(['a bc', 'C:\\tools\\gopls.exe', ''])
})

it('round-trips arguments with spaces and both quote characters', () => {
  const parts = ['~/ts-server', "quote'$`", 'a b', `x'y"z`, 'C:\\Program Files\\x.exe', '', `"'"`]
  expect(formatCommandLine(parts)).toMatch(/^~\/ts-server /)
  expect(splitCommandLine(formatCommandLine(parts))).toEqual(parts)
})

it.each([`a 'b`, 'a "b'])('rejects unfinished quotes in %s', (text) => {
  expect(() => splitCommandLine(text)).toThrow(SyntaxError)
})
