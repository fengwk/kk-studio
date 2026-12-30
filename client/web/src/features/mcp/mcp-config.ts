import { isRecord } from '@/shared/lib/value'
import { inputLimits } from '@/shared/api/generated/contracts'
import { controls, fail, hasUnknownField, nonblankText, parseAuthority, validUnicode } from '@/shared/lib/config-validation'
import type { McpServerConfigDTO } from '@/shared/api/generated/contracts'

const mcpServerFields = [
  'type', 'command', 'args', 'url', 'enabled', 'description', 'timeoutSeconds',
  'cwd', 'includeTools', 'excludeTools',
]

function javaTrim(value: string): string {
  // Java String.trim removes code units at or below U+0020.
  // eslint-disable-next-line no-control-regex
  return value.replace(/^[\u0000-\u0020]+|[\u0000-\u0020]+$/g, '')
}

function stringList(
  value: unknown,
  path: string,
): string[] {
  if (value === null || value === undefined) {
    return []
  }
  if (!Array.isArray(value)) fail(path)
  if (value.length === 0) {
    return []
  }
  return value.map((item, index) => {
    const field = `${path}[${index}]`
    if (typeof item !== 'string' || item.trim().length === 0 || controls.test(item) || !validUnicode(item)) fail(field)
    if (item.length > 4096) fail(field)
    return item
  })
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

export function validateConfig(node: unknown): McpServerConfigDTO {
  const serverPath = 'config'
  if (!isRecord(node) || hasUnknownField(node, mcpServerFields)) fail(serverPath)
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
    const args = stringList(node.args, `${serverPath}.args`)
    if (command.length > 4096 || args.length + 1 > 128) fail(`${serverPath}.command`)
    return { ...common, type: 'stdio', command, args, cwd }
  } else if (node.type === 'http' && node.command == null && node.args == null) {
    if (node.cwd != null) fail(`${serverPath}.cwd`)
    const urlPath = `${serverPath}.url`
    const url = nonblankText(node.url, urlPath)
    if (url.length > inputLimits.configUrlChars) fail(urlPath)
    const authority = /^https?:\/\/([^/]+)(?:\/|$)/i.exec(url)?.[1]
    if (!authority || /[?#\\\s]/.test(url)) fail(urlPath)
    parseAuthority(authority, urlPath)
    return { ...common, type: 'http', url, cwd: null }
  } else fail('config.type')
}
