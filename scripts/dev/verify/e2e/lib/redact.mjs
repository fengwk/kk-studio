/** 报告脱敏：把疑似凭据的取值替换为固定掩码（Node 原生，无依赖）。 */

import { writeFileSync } from 'node:fs'

const MASK = '[REDACTED]'

const HEADER = /^(?:authorization|proxy-authorization|cookie|set-cookie)$/i
const SESSION_COOKIE = /^(?:__Host-)?studio_session$/i
const SECRET_KEY = /(?:api[-_]?key|access[-_]?key|secret[-_]?key|password|token|credentials?|secret)(?:[-_]?value)?$/i

function isSensitive(key, inherited) {
  if (HEADER.test(key) || SESSION_COOKIE.test(key) || SECRET_KEY.test(key)) return true
  // 凭据容器里的值默认为敏感，但业务 ID 和用量不是凭据；不按 UUID 或数字的形状猜测。
  return inherited && !/(?:^id$|[-_]id|Id|ID)$/.test(key) && !/(?:tokens|token[-_]?count)$/i.test(key)
}

// HTTP 错误正文可能被截断，末尾的引号可缺失。
const QUOTED = String.raw`"(?:\\.|[^"\\\r\n])*"?|'(?:\\.|[^'\\\r\n])*'?`

/** 混合文本可能同时含原始 HTTP 头和 JSON 错误正文；保留字段名与结构。 */
export function redactSecrets(text) {
  if (text == null) return text
  const source = String(text)
  const tokens = new RegExp(
    String.raw`(?<![\w'"-])(["']?)([\w-]+)\1[ \t]*([:=])[ \t]*|(?<!\w)(${QUOTED})|([{}\[\]])`,
    'g',
  )
  const scalar = new RegExp(String.raw`\[REDACTED\]|${QUOTED}|[^\s,"'\x60}\]]+`, 'y')
  const cookieValue = new RegExp(String.raw`\[REDACTED\]|${QUOTED}|[^\s,;"'\x60}&\]]+`, 'y')
  const headerValue = /[^\r\n]+/y
  const containers = []
  let output = ''
  let copied = 0

  for (let token; (token = tokens.exec(source));) {
    const [, quote, key, separator, quoted, bracket] = token
    const inherited = containers.at(-1)?.sensitive ?? false
    if (key !== undefined) {
      if (quote) {
        while (/\s/.test(source[tokens.lastIndex] ?? '')) tokens.lastIndex++
      }
      const start = tokens.lastIndex
      const opener = source[start]
      const sensitive = isSensitive(key, inherited)
      const compound = opener === '{' || (opener === '[' && !source.startsWith(MASK, start))
      const rawHeader = !quote && separator === ':' && HEADER.test(key)
        && (!containers.length || (!compound && opener !== '"' && opener !== "'"))
      if (compound && !rawHeader) {
        containers.push({ close: opener === '{' ? '}' : ']', sensitive })
        tokens.lastIndex++
      } else if (sensitive) {
        const valuePattern = rawHeader ? headerValue : (SESSION_COOKIE.test(key) ? cookieValue : scalar)
        valuePattern.lastIndex = start
        const value = valuePattern.exec(source)?.[0]
        if (!value || ((quote || inherited) && /^(?:true|false|null|-?\d+(?:\.\d+)?(?:e[+-]?\d+)?)$/i.test(value))) continue
        const valueQuote = !rawHeader && /^["']/.test(value) ? value[0] : ''
        const markdownEnd = rawHeader && value.endsWith('`') ? '`' : ''
        output += `${source.slice(copied, token.index)}${quote}${key}${quote}: ${valueQuote}${MASK}${valueQuote}${markdownEnd}`
        tokens.lastIndex = copied = valuePattern.lastIndex
      }
    } else if (bracket === '{' || bracket === '[') {
      containers.push({ close: bracket === '{' ? '}' : ']', sensitive: inherited })
    } else if (bracket && bracket === containers.at(-1)?.close) {
      containers.pop()
    } else if (quoted) {
      const endQuote = quoted.length > 1 && quoted.endsWith(quoted[0]) ? quoted[0] : ''
      const value = quoted.slice(1, quoted.length - endQuote.length)
      const masked = inherited ? MASK : /[:=]/.test(value) ? redactSecrets(value) : value
      if (masked !== value) {
        output += `${source.slice(copied, token.index)}${quoted[0]}${masked}${endQuote}`
        copied = tokens.lastIndex
      }
    }
  }
  return output + source.slice(copied)
}

/** JSON 值先脱敏再序列化，避免转义后的错误正文漏检；数字统计保持原值。 */
function redactReportValue(value, sensitive = false) {
  if (typeof value === 'string') return sensitive ? MASK : redactSecrets(value)
  if (Array.isArray(value)) return value.map((item) => redactReportValue(item, sensitive))
  if (value !== null && typeof value === 'object') {
    return Object.fromEntries(Object.entries(value).map(([key, item]) => [
      key,
      redactReportValue(item, isSensitive(key, sensitive)),
    ]))
  }
  return value
}

/** 报告的唯一写盘入口：JSON 保持结构，文本先脱敏，二进制制品逐字节保留。 */
export function writeReportArtifact(file, content) {
  if (Buffer.isBuffer(content) || content instanceof Uint8Array) {
    writeFileSync(file, content)
    return
  }
  const text = String(content)
  const sanitized = String(file).endsWith('.json')
    ? `${JSON.stringify(redactReportValue(JSON.parse(text)), null, 2)}\n`
    : redactSecrets(text)
  writeFileSync(file, sanitized, 'utf8')
}
