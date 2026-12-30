import { isRecord } from '@/shared/lib/value'
import { inputLimits } from '@/shared/api/generated/contracts'
import type { EnvironmentDefinitionDTO, SecretUpdate } from '@/shared/api/generated/contracts'
import { controls, fail, hasUnknownField, nonblankText, parseAuthority, validUnicode } from '@/shared/lib/config-validation'
export { EnvironmentConfigValidationError } from '@/shared/lib/config-validation'

export const DEFAULT_BUILTIN_AGENTS_MD_PATH = '~/.agents/AGENTS.md'
const configFields = ['bashExecutable', 'proxyUrl', 'builtinAgentsMdPaths', 'localAgent']

function stringOrNull(value: unknown, field: string): string | null {
  if (value === null || value === undefined) return null
  if (typeof value !== 'string') fail(field)
  return value
}

/**
 * 只按原始文本解析 HTTP(S) URL，不依赖 WHATWG URL 的默认端口/主机大小写归一化。
 * 调用方仅接受空 path 或单个 /，因此空 ? / # 段也不会被吞掉。
 */
function parseHttpUrl(
  value: unknown,
  field: string,
  schemes: readonly string[],
): { scheme: string; authority: string; port: number | null } {
  const raw = nonblankText(value, field)
  if (/[\s\\]/.test(raw) || [...raw].some((char) => char.codePointAt(0)! > 0x7e)) fail(field)
  const schemeMatch = /^([A-Za-z][A-Za-z0-9+.-]*):\/\//.exec(raw)
  if (schemeMatch === null) fail(field)
  const scheme = schemeMatch[1]!.toLowerCase()
  if (!schemes.includes(scheme)) fail(field)
  const rest = raw.slice(schemeMatch[0].length)
  const cut = rest.search(/[/?#]/)
  const authority = cut === -1 ? rest : rest.slice(0, cut)
  const suffix = cut === -1 ? '' : rest.slice(cut)
  if (suffix !== '' && suffix !== '/') fail(field)
  return { scheme, authority, port: parseAuthority(authority, field) }
}


/**
 * 卡片代理：null/空白表示显式直连；非空只接受无认证且带显式端口的 http://host:port。
 * 端口按原始 authority 解析，因此 http://proxy:80 不会被 URL.port 的空字符串误判为无端口。
 */
function proxy(value: unknown): string | null {
  const raw = stringOrNull(value, 'daemonConfig.proxyUrl')
  if (raw === null || raw.trim().length === 0) return null
  const parsed = parseHttpUrl(raw, 'daemonConfig.proxyUrl', ['http'])
  if (parsed.port === null) fail('daemonConfig.proxyUrl')
  const normalized = `http://${parsed.authority}`
  if (normalized.length > inputLimits.configUrlChars) fail('daemonConfig.proxyUrl')
  return normalized
}

function bashExecutable(value: unknown): string | null {
  const raw = stringOrNull(value, 'daemonConfig.bashExecutable')
  if (raw === null) return null
  if (raw.trim().length === 0 || controls.test(raw)) fail('daemonConfig.bashExecutable')
  return raw
}

export interface VariableDraft {
  saved?: boolean
  name: string
  value: string | null
}

export function variablePatch(saved: Record<string, boolean>, rows: VariableDraft[]) {
  const updates = new Map<string, SecretUpdate>()
  const names = new Set<string>()
  for (const [index, { name, value }] of rows.entries()) {
    if (index >= 64 || !/^[A-Za-z_][A-Za-z0-9_]{0,255}$/.test(name) || names.has(name) ||
        (value !== null && (!value || value.trim() !== value || /^[*•·●◦⁃\s-]+$/.test(value) ||
          controls.test(value) || !validUnicode(value) || new TextEncoder().encode(value).length > 4096))) {
      fail(`variables[${index}]`)
    }
    names.add(name)
    if (value !== null) updates.set(name, { operation: 'SET', value })
  }
  for (const key of Object.keys(saved)) {
    if (!names.has(key)) updates.set(key, { operation: 'CLEAR' })
  }
  return updates.size ? Object.fromEntries(updates) : undefined
}

export function builtinAgentsMdPathIssue(entry: string, previous: readonly string[]): 'format' | 'duplicate' | 'limit' | 'length' | undefined {
  if (previous.length >= 16) return 'limit'
  if (entry.length > 4096) return 'length'
  const homeRelative = /^(?:~|\$HOME|\$\{HOME\})(?:[\\/]|$)/.test(entry)
  const absolute = /^(?:\/|[A-Za-z]:[\\/]|\\\\[^\\]+\\[^\\])/.test(entry)
  if (controls.test(entry) || !validUnicode(entry) || (!absolute && !homeRelative)) return 'format'
  if (previous.includes(entry)) return 'duplicate'
}

function validateBuiltinAgentsMdPaths(value: unknown): string[] {
  const field = 'daemonConfig.builtinAgentsMdPaths'
  if (value === undefined) return [DEFAULT_BUILTIN_AGENTS_MD_PATH]
  if (!Array.isArray(value) || value.length > 16) fail(field)
  const paths: string[] = []
  for (const [index, item] of value.entries()) {
    if (typeof item !== 'string' || builtinAgentsMdPathIssue(item, paths)) fail(`${field}[${index}]`)
    paths.push(item)
  }
  return paths
}

/**
 * 返回与后端相同的完整 canonical 配置：空白代理为直连、
 * extensions 小写、markers 去空白、可选数组补空。
 */
export function validateDaemonConfig(config: EnvironmentDefinitionDTO): EnvironmentDefinitionDTO {
  const input: unknown = config
  if (!isRecord(input) || hasUnknownField(input, configFields)) fail('daemonConfig')
  const limit = config.localAgent?.maxConcurrentSessions
  if (config.localAgent != null && (limit === undefined || !Number.isInteger(limit) || limit < 1 || limit > 128)) {
    fail('daemonConfig.localAgent')
  }
  return {
    bashExecutable: bashExecutable(config.bashExecutable),
    proxyUrl: proxy(config.proxyUrl),
    builtinAgentsMdPaths: validateBuiltinAgentsMdPaths(config.builtinAgentsMdPaths),
    localAgent: config.localAgent ?? null,
  }
}

/** 名称创建后不可变；创建请求只发送去首尾空白后的合法名称。 */
export function validateEnvironmentName(raw: string): string {
  if (raw.trim().length === 0) fail('name')
  if (raw !== raw.trim()) fail('name')
  if (raw.includes('/')) fail('name')
  if (raw.length > 64) fail('name')
  if (controls.test(raw)) fail('name')
  return raw
}

/** 备注可为空；保存时去首尾空白，拒绝控制字符与超过 512 字符的文本。 */
export function validateEnvironmentNote(raw: string): string | null {
  if (controls.test(raw)) fail('note')
  const note = raw.trim()
  if (note.length === 0) return null
  if (note.length > 512) fail('note')
  return note
}
