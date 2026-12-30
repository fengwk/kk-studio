import type { McpSecretUpdateDTO, McpServerCreateDTO, McpServerDTO, SecretUpdate } from '@/shared/api/generated/contracts'
import { controls, fail, validSecretValue, validUnicode } from '@/shared/lib/config-validation'
import { formatCommandLine, splitCommandLine } from './command-line'
import { validateConfig } from './mcp-config'

export type Credential = {
  id: number
  kind: 'env' | 'headers'
  key: string
  value: string
  configured?: boolean
}

export function mcpDraft(server?: McpServerDTO) {
  const config = server?.config
  const credentials: Credential[] = Object.entries(server?.secretConfigured ?? {}).map(([path, configured], id) => ({
    id, kind: path.startsWith('env.') ? 'env' : 'headers', key: path.slice(path.indexOf('.') + 1), value: '', configured,
  }))
  return {
    name: server?.name ?? '', type: config?.type ?? 'stdio', url: config?.url ?? '',
    command: config?.command ? formatCommandLine([config.command, ...config.args ?? []]) : '',
    enabled: config?.enabled ?? true, description: config?.description ?? '', cwd: config?.cwd ?? '',
    timeoutSeconds: config?.timeoutSeconds?.toString() ?? '', includeTools: config?.includeTools ?? [], excludeTools: config?.excludeTools ?? [],
    credentials, savedKeys: credentials.map(({ kind, key }) => ({ kind, key })),
  }
}

export type ServerDraft = ReturnType<typeof mcpDraft>

function commandParts(text: string) {
  try {
    const [command, ...args] = splitCommandLine(text)
    return { command, args }
  } catch (error) {
    if (!(error instanceof SyntaxError)) throw error
    fail('config.command')
  }
}

export function serverConfig(draft: ServerDraft): McpServerCreateDTO {
  const { name, type, command, url, credentials, savedKeys, enabled, description, cwd, timeoutSeconds, includeTools, excludeTools } = draft
  if (!/^[A-Za-z0-9_.-]{1,256}$/.test(name)) fail('name')
  const config = validateConfig({
    enabled, description: description.trim() ? description : null,
    timeoutSeconds: timeoutSeconds.trim() ? Number(timeoutSeconds) : null,
    includeTools, excludeTools, type,
    ...(type === 'stdio' ? { ...commandParts(command), cwd: cwd.trim() ? cwd : null } : { url }),
  })
  const kind = type === 'stdio' ? 'env' : 'headers'
  const keys = new Set<string>()
  const secretPatch: McpSecretUpdateDTO = {}
  function write(target: Credential['kind'], key: string, update: SecretUpdate) {
    const entries: Record<string, SecretUpdate> = secretPatch[target] ??= Object.create(null)
    entries[key] = update
  }
  for (const row of credentials) {
    if (row.kind !== kind) continue
    const key = row.configured === undefined ? row.key.trim() : row.key
    const changed = row.configured === undefined || row.value !== ''
    if (keys.size >= 64 || !key || keys.has(key) || key.length > 256 || controls.test(key) || !validUnicode(key)
      || (changed && (controls.test(row.value) || !validSecretValue(row.value)))) fail(`secretPatch.${row.id}`)
    keys.add(key)
    if (changed) write(kind, key, { operation: 'SET', value: row.value })
  }
  // Changing transport must also remove credentials that are no longer visible.
  for (const old of savedKeys) {
    if (old.kind !== kind || !keys.has(old.key)) write(old.kind, old.key, { operation: 'CLEAR' })
  }
  return { name, config, ...(Object.keys(secretPatch).length && { secretPatch }) }
}
