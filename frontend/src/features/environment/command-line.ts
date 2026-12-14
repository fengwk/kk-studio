// Only quotes have special meaning inside an argument. Backslashes are literal.
export function splitCommandLine(text: string): string[] {
  const parts: string[] = []
  let part: string | undefined
  let quote = ''
  for (const char of text) {
    if (quote && char === quote) {
      quote = ''
    } else if (!quote && (char === '"' || char === "'")) {
      quote = char
      part ??= ''
    } else if (!quote && /\s/.test(char)) {
      if (part !== undefined) parts.push(part)
      part = undefined
    } else {
      part = (part ?? '') + char
    }
  }
  if (quote) throw new SyntaxError('Unterminated quote')
  if (part !== undefined) parts.push(part)
  return parts
}

export function formatCommandLine(parts: string[]): string {
  return parts.map((part) => {
    if (part && !/[\s'"]/.test(part)) return part
    if (!part.includes('"')) return `"${part}"`
    return `'${part.replaceAll("'", `'"'"'`)}'`
  }).join(' ')
}
