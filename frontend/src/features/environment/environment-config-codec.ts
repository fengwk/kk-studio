import type {
  DaemonConfigDTO,
  DaemonLspConfiguration,
  DaemonLspServerConfiguration,
  DaemonMcpServerConfiguration,
  McpSecretUpdateDTO,
  SecretUpdate,
} from '@/shared/api/generated/contracts'

/**
 * 卡片配置校验失败。只携带字段路径；message 与异常都不包含输入值，
 * 组件据此渲染字段级 i18n 文案。
 */
export class EnvironmentConfigValidationError extends Error {
  readonly field: string

  constructor(field: string) {
    super(`Invalid ${field}`)
    this.name = 'EnvironmentConfigValidationError'
    this.field = field
  }
}

function fail(field: string): never {
  throw new EnvironmentConfigValidationError(field)
}

// Java Character.isISOControl (C0 + C1) plus the JSON/JS line separators.
// eslint-disable-next-line no-control-regex
const controls = /[\u0000-\u001f\u007f-\u009f\u2028\u2029]/
export const DEFAULT_BUILTIN_AGENTS_MD_PATH = '~/.agents/AGENTS.md'
const configFields = ['bashExecutable', 'lsp', 'proxyUrl', 'builtinAgentsMdPaths', 'localAgent', 'mcpServers']
const serverFields = [
  'command', 'extensions', 'rootMarkers', 'firstMatchMarkers',
  'enabled', 'env',
]
const mcpServerFields = [
  'type', 'command', 'args', 'url', 'enabled', 'description', 'timeoutSeconds',
  'cwd', 'includeTools', 'excludeTools',
]
const serverIdPattern = /^[A-Za-z0-9_.-]{1,256}$/
const canonicalDecimal = /^(0|[1-9]\d*)$/

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function hasUnknownField(value: Record<string, unknown>, allowed: string[]): boolean {
  return Object.keys(value).some((key) => !allowed.includes(key))
}

function stringOrNull(value: unknown, field: string): string | null {
  if (value === null || value === undefined) return null
  if (typeof value !== 'string') fail(field)
  return value
}

function javaTrim(value: string): string {
  // Java String.trim removes code units at or below U+0020.
  // eslint-disable-next-line no-control-regex
  return value.replace(/^[\u0000-\u0020]+|[\u0000-\u0020]+$/g, '')
}

function validUnicode(value: string): boolean {
  // In Unicode mode a valid surrogate pair is a single code point outside this range.
  return !/[\uD800-\uDFFF]/u.test(value)
}

function nonblankText(value: unknown, field: string): string {
  if (typeof value !== 'string' || value.trim().length === 0 || controls.test(value)) fail(field)
  return value
}

const hostnamePattern =
  /^[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*\.?$/
const portPattern = /^[0-9]{1,5}$/

/** 解析显式端口；保留原始 authority（含 :80 与 host 大小写），与 Java codec 一致。 */
function parsePort(value: string, field: string): number {
  if (!portPattern.test(value)) fail(field)
  const port = Number(value)
  if (port < 1 || port > 65535) fail(field)
  return port
}

function validateBracketedHost(host: string, field: string): void {
  if (!host.includes(':')) fail(field)
  let url: URL
  try {
    url = new URL(`http://[${host}]`)
  } catch {
    return fail(field)
  }
  if (!url.hostname.startsWith('[')) fail(field)
}

function validateHostname(host: string, field: string): void {
  if (!hostnamePattern.test(host)) fail(field)
  // WHATWG URL 会把 127.0.0.999 当作域名；Java URI.getHost 将其视为非法 IPv4，
  // 因此对纯数字点分 host 额外校验四段 0..255。
  if (host.includes('.') && /^[0-9.]+$/.test(host)) {
    const octets = host.split('.')
    if (
      octets.length !== 4 ||
      octets.some((octet) => !/^[0-9]{1,3}$/.test(octet) || Number(octet) > 255)
    ) {
      fail(field)
    }
  }
}

/** 严格解析 authority：拒绝空 userinfo、空端口和非法 host/port。 */
function parseAuthority(value: string, field: string): number | null {
  if (value.length === 0 || value.includes('@')) fail(field)
  let host: string
  let portText: string | null = null
  let bracketed = false
  if (value.startsWith('[')) {
    const close = value.indexOf(']')
    if (close <= 1) fail(field)
    host = value.slice(1, close)
    bracketed = true
    const suffix = value.slice(close + 1)
    if (suffix !== '') {
      if (!suffix.startsWith(':')) fail(field)
      portText = suffix.slice(1)
    }
  } else {
    if (value.includes('[') || value.includes(']')) fail(field)
    const colon = value.indexOf(':')
    if (colon !== -1) {
      if (colon !== value.lastIndexOf(':')) fail(field)
      host = value.slice(0, colon)
      portText = value.slice(colon + 1)
    } else {
      host = value
    }
  }
  if (host.length === 0) fail(field)
  if (bracketed) validateBracketedHost(host, field)
  else validateHostname(host, field)
  return portText === null ? null : parsePort(portText, field)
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
  return `http://${parsed.authority}`
}

function bashExecutable(value: unknown): string | null {
  const raw = stringOrNull(value, 'daemonConfig.bashExecutable')
  if (raw === null) return null
  if (raw.trim().length === 0 || controls.test(raw)) fail('daemonConfig.bashExecutable')
  return raw
}

function stringList(
  value: unknown,
  path: string,
  required: boolean,
  kind: 'plain' | 'extension' | 'marker',
): string[] {
  if (value === null || value === undefined) {
    if (required) fail(path)
    return []
  }
  if (!Array.isArray(value)) fail(path)
  if (value.length === 0) {
    if (required) fail(path)
    return []
  }
  return value.map((item, index) => {
    const field = `${path}[${index}]`
    if (kind === 'extension') {
      if (typeof item !== 'string' || !isLspExtension(item)) fail(field)
      return item.trim().toLowerCase()
    }
    if (typeof item !== 'string' || item.trim().length === 0 || controls.test(item) || !validUnicode(item)) fail(field)
    if ((kind === 'marker' ? item.trim() : item).length > 4096) fail(field)
    if (kind === 'marker') {
      const marker = item.trim()
      const segments = marker.replaceAll('\\', '/').split('/')
      const traversal = segments.some((part) => part === '..' || part === '.' || part === '')
      if (marker.startsWith('/') || marker.startsWith('\\') || marker.includes(':') || traversal) {
        fail(field)
      }
      return marker
    }
    return item
  })
}

export function isLspExtension(item: string): boolean {
  const extension = item.trim().toLowerCase()
  return extension.length >= 2 && extension.length <= 4096 && extension.startsWith('.')
    && !/[\\/]/.test(extension) && !controls.test(item) && validUnicode(item)
}

function lspEnvironment(value: unknown, field: string): Record<string, string> {
  if (value === null || value === undefined) return Object.create(null)
  if (!isPlainObject(value)) fail(field)
  const entries = Object.entries(value)
  if (entries.length > 64) fail(field)
  const env: Record<string, string> = Object.create(null)
  for (const [key, item] of entries) {
    const itemField = `${field}.${key}`
    if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(key) || key.length > 256) fail(itemField)
    if (typeof item !== 'string' || item.length > 4096 || controls.test(item) || !validUnicode(item)) fail(itemField)
    env[key] = item
  }
  return env
}

function lspConfiguration(value: unknown): DaemonLspConfiguration | null {
  if (value === null || value === undefined) return null
  if (!isPlainObject(value) || hasUnknownField(value, ['servers'])) fail('daemonConfig.lsp')
  const nodes = value.servers
  if (!isPlainObject(nodes) || Object.keys(nodes).length === 0) {
    fail('daemonConfig.lsp.servers')
  }
  const servers: Record<string, DaemonLspServerConfiguration> = Object.create(null)
  for (const [id, node] of Object.entries(nodes)) {
    const path = `daemonConfig.lsp.servers.${id}`
    if (!serverIdPattern.test(id) || !isPlainObject(node) || hasUnknownField(node, serverFields)) {
      fail(path)
    }
    if (node.enabled !== undefined && typeof node.enabled !== 'boolean') fail(`${path}.enabled`)
    servers[id] = {
      command: stringList(node.command, `${path}.command`, true, 'plain'),
      extensions: stringList(node.extensions, `${path}.extensions`, true, 'extension'),
      rootMarkers: stringList(node.rootMarkers, `${path}.rootMarkers`, false, 'marker'),
      firstMatchMarkers: stringList(
        node.firstMatchMarkers,
        `${path}.firstMatchMarkers`,
        false,
        'marker',
      ),
      enabled: node.enabled === undefined ? true : node.enabled,
      env: lspEnvironment(node.env, `${path}.env`),
    }
  }
  return { servers }
}

function toolNames(value: unknown, field: string): string[] {
  if (value === null || value === undefined) return []
  if (!Array.isArray(value) || value.length > 128) fail(field)
  const seen = new Set<string>()
  return value.map((item, index) => {
    const itemField = `${field}[${index}]`
    if (typeof item !== 'string' || !item.trim() || item.length > 256 || controls.test(item) || !validUnicode(item) || seen.has(item)) fail(itemField)
    seen.add(item)
    return item
  })
}

function cwdPath(value: unknown, field: string): string {
  if (typeof value !== 'string' || value.length > 4096 || controls.test(value) || !validUnicode(value)) fail(field)
  const absolute = value.startsWith('/') || /^[A-Za-z]:[\\/]/.test(value) || value.startsWith('\\\\')
  const homeRelative = value === '~' || value.startsWith('~/')
  if (!absolute && !homeRelative) fail(field)
  return value
}

function mcpConfiguration(value: unknown): DaemonConfigDTO['mcpServers'] {
  if (value == null) return null
  const path = 'daemonConfig.mcpServers'
  if (!isPlainObject(value)) fail(path)
  const servers: Record<string, DaemonMcpServerConfiguration> = Object.create(null)
  for (const [id, node] of Object.entries(value)) {
    const serverPath = `${path}.${id}`
    if (!serverIdPattern.test(id) || !isPlainObject(node) || hasUnknownField(node, mcpServerFields)) fail(serverPath)
    if (node.enabled !== undefined && typeof node.enabled !== 'boolean') fail(`${serverPath}.enabled`)
    let description: string | null = null
    if (node.description != null) {
      if (typeof node.description !== 'string') fail(`${serverPath}.description`)
      description = javaTrim(node.description)
      if (controls.test(description) || !validUnicode(description)) fail(`${serverPath}.description`)
      if (description.length > 200) fail(`${serverPath}.description`)
      if (!description) description = null
    }
    let timeoutSeconds: number | null = null
    if (node.timeoutSeconds != null) {
      if (typeof node.timeoutSeconds !== 'number' || !Number.isInteger(node.timeoutSeconds) || node.timeoutSeconds < 1 || node.timeoutSeconds > 3600) fail(`${serverPath}.timeoutSeconds`)
      timeoutSeconds = node.timeoutSeconds
    }
    const includeTools = toolNames(node.includeTools, `${serverPath}.includeTools`)
    const excludeTools = toolNames(node.excludeTools, `${serverPath}.excludeTools`)
    const common = { enabled: node.enabled === undefined ? true : node.enabled, description, timeoutSeconds, includeTools, excludeTools }
    if (node.type === 'stdio' && node.url == null) {
      const cwd = node.cwd == null ? null : cwdPath(node.cwd, `${serverPath}.cwd`)
      const command = nonblankText(node.command, `${serverPath}.command`)
      const args = stringList(node.args, `${serverPath}.args`, false, 'plain')
      if (command.length > 4096 || args.length + 1 > 128) fail(`${serverPath}.command`)
      servers[id] = { ...common, type: 'stdio', command, args, cwd }
    } else if (node.type === 'http' && node.command == null && node.args == null) {
      if (node.cwd != null) fail(`${serverPath}.cwd`)
      const urlPath = `${serverPath}.url`
      const url = nonblankText(node.url, urlPath)
      const authority = /^https?:\/\/([^/]+)(?:\/|$)/i.exec(url)?.[1]
      if (!authority || /[?#\\\s]/.test(url)) fail(urlPath)
      parseAuthority(authority, urlPath)
      servers[id] = { ...common, type: 'http', url, cwd: null }
    } else fail(serverPath)
  }
  return servers
}

export type McpSecretDraft = {
  id: number
  server: string
  kind: 'env' | 'headers'
  key: string
  value: string
  clear: boolean
}

/** Ordinary config never carries secret values; only explicit SET/CLEAR rows are sent. */
export function mcpSecretPatch(rows: McpSecretDraft[], servers: DaemonConfigDTO['mcpServers']): Record<string, McpSecretUpdateDTO> | undefined {
  if (!rows.length) return undefined
  const patch: Record<string, McpSecretUpdateDTO> = Object.create(null)
  for (const { id: rowId, server, kind, key, value, clear } of rows) {
    const path = `mcpSecretPatch.${server}.${rowId}`
    const id = server.trim()
    const name = key.trim()
    if (!servers || !Object.hasOwn(servers, id) || !name || name.length > 256 || controls.test(name) || (!clear && !value.trim())) fail(path)
    const entry = patch[id] ??= {}
    const secrets: Record<string, SecretUpdate> = (entry[kind] ??= Object.create(null))
    if (Object.hasOwn(secrets, name)) fail(path)
    secrets[name] = clear ? { operation: 'CLEAR' } : { operation: 'SET', value }
  }
  return patch
}

/** Compare public MCP settings by ID; unchanged servers keep their write-only credentials. */
export function changesExistingMcpServer(previous: DaemonConfigDTO['mcpServers'], next: DaemonConfigDTO['mcpServers']): boolean {
  return Object.entries(previous ?? {}).some(([id, old]) => {
    const current = next && Object.hasOwn(next, id) ? next[id] : undefined
    return current?.type !== old.type || (current?.command ?? null) !== (old.command ?? null)
      || (current?.url ?? null) !== (old.url ?? null)
      || JSON.stringify(current?.args ?? []) !== JSON.stringify(old.args ?? [])
  })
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
export function validateDaemonConfig(config: DaemonConfigDTO): DaemonConfigDTO {
  const input: unknown = config
  if (!isPlainObject(input) || hasUnknownField(input, configFields)) fail('daemonConfig')
  const limit = config.localAgent?.maxConcurrentSessions
  if (config.localAgent != null && (limit === undefined || !Number.isInteger(limit) || limit < 1 || limit > 128)) {
    fail('daemonConfig.localAgent')
  }
  return {
    bashExecutable: bashExecutable(config.bashExecutable),
    lsp: lspConfiguration(config.lsp),
    proxyUrl: proxy(config.proxyUrl),
    builtinAgentsMdPaths: validateBuiltinAgentsMdPaths(config.builtinAgentsMdPaths),
    ...(config.localAgent !== undefined && { localAgent: config.localAgent }),
    ...(config.mcpServers !== undefined && { mcpServers: mcpConfiguration(config.mcpServers) }),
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

/** runtime 版本与卡片版本都是 canonical 非负十进制字符串，比较必须避免 Number 精度损失。 */
export function compareEnvironmentVersions(left: string, right: string): number | null {
  if (!canonicalDecimal.test(left) || !canonicalDecimal.test(right)) return null
  const a = BigInt(left)
  const b = BigInt(right)
  return a === b ? 0 : a < b ? -1 : 1
}
