import type { DaemonConfigDTO, DaemonMcpServerConfiguration } from '@/shared/api/generated/contracts'
import { formatCommandLine, splitCommandLine } from './command-line'
import { EnvironmentConfigValidationError, mcpSecretFieldPath, mcpServerFieldPath, type McpSecretDraft } from './environment-config-codec'

export type Credential = Pick<McpSecretDraft, 'id' | 'kind' | 'key' | 'value'> & { configured?: boolean }

function savedCredentials(server?: DaemonMcpServerConfiguration): Credential[] {
  return Object.entries(server?.secretConfigured ?? {}).map(([path, configured], id) => ({
    id, kind: path.startsWith('env.') ? 'env' : 'headers', key: path.slice(path.indexOf('.') + 1), value: '', configured,
  }))
}

export function mcpDraft(uid: number, name = '', server?: DaemonMcpServerConfiguration) {
  const credentials = savedCredentials(server)
  return {
    uid, name, saved: !!server, type: server?.type ?? 'stdio', url: server?.url ?? '',
    command: server?.command ? formatCommandLine([server.command, ...server.args ?? []]) : '',
    enabled: server?.enabled ?? true, description: server?.description ?? '', cwd: server?.cwd ?? '',
    timeoutSeconds: server?.timeoutSeconds?.toString() ?? '', includeTools: server?.includeTools ?? [], excludeTools: server?.excludeTools ?? [],
    credentials, savedKeys: credentials.map(({ id, kind, key }) => ({ id, kind, key })),
  }
}

export function serverDrafts(config?: DaemonConfigDTO) {
  return {
    mcp: Object.entries(config?.mcpServers ?? {}).map(([name, server], index) => mcpDraft(index, name, server)),
  }
}

export type ServerDrafts = ReturnType<typeof serverDrafts>

type ServerDraft = ReturnType<typeof mcpDraft>

/** Rebase write-only fields by key, not by row position. Missing saved rows are explicit removals. */
export function refreshServerCredentials(previous: ServerDraft | undefined, draft: ServerDraft, latest?: ServerDraft): ServerDraft {
  const identity = (row: Pick<Credential, 'kind' | 'key'>) => `${row.kind}.${row.key.trim()}`
  // Recreating a server with the same name drops its savedKeys, not the intent to clear them.
  const saved = new Set(previous?.savedKeys.map(identity))
  const local = new Map(draft.credentials.map(row => [identity(row), row]))
  const credentials: Credential[] = []
  for (const row of latest?.credentials ?? []) {
    const key = identity(row)
    const edit = local.get(key)
    if (edit || !saved.has(key)) credentials.push({ ...row, value: edit?.value ?? '' })
    local.delete(key)
  }
  // Keep explicit writes even when the corresponding saved key disappeared remotely.
  let id = latest?.credentials.length ?? 0
  for (const row of local.values()) {
    if (row.configured === undefined || row.value !== '') {
      credentials.push({ id: id++, kind: row.kind, key: row.key, value: row.value })
    }
  }
  return { ...draft, credentials, savedKeys: latest?.savedKeys ?? [], saved: !!latest }
}

function commandParts(text: string, path: string) {
  try {
    return splitCommandLine(text)
  } catch (error) {
    if (!(error instanceof SyntaxError)) throw error
    throw new EnvironmentConfigValidationError(`${path}.command`)
  }
}

export function serverConfig(drafts: ServerDrafts, baseline?: DaemonConfigDTO) {
  const mcpServers: Record<string, DaemonMcpServerConfiguration> = Object.create(null)
  const secretRows: McpSecretDraft[] = []
  for (const { name, saved, type, command, url, credentials, savedKeys, enabled, description, cwd, timeoutSeconds, includeTools, excludeTools } of drafts.mcp) {
    const path = mcpServerFieldPath(name)
    if (Object.hasOwn(mcpServers, name)) throw new EnvironmentConfigValidationError(path)
    const options = {
      enabled, description: description.trim() ? description : null,
      timeoutSeconds: timeoutSeconds.trim() ? Number(timeoutSeconds) : null,
      includeTools, excludeTools,
    }
    if (type === 'stdio') {
      const [executable, ...args] = commandParts(command, path)
      mcpServers[name] = { ...options, type, command: executable, args, cwd: cwd.trim() ? cwd : null }
    } else {
      mcpServers[name] = { ...options, type, url, cwd: null }
    }
    const kind = type === 'stdio' ? 'env' : 'headers'
    const active = credentials.filter((row) => row.kind === kind)
    const keys = new Set<string>()
    for (const { id, key, value, configured } of active) {
      if (keys.has(key.trim())) throw new EnvironmentConfigValidationError(mcpSecretFieldPath(name, id))
      keys.add(key.trim())
      if (configured === undefined || value !== '') secretRows.push({ id, server: name, kind, key, value, clear: false })
    }
    // A removed and re-added ID, or a type switch, must not keep credentials the form no longer shows.
    const previous = baseline?.mcpServers && Object.hasOwn(baseline.mcpServers, name)
      ? baseline.mcpServers[name]
      : undefined
    const original = previous && (!saved || previous.type !== type) ? savedCredentials(previous) : savedKeys
    for (const old of original) {
      if (old.kind !== kind || !keys.has(old.key)) {
        secretRows.push({ id: old.id, server: name, kind: old.kind, key: old.key, value: '', clear: true })
      }
    }
  }
  return {
    mcpServers: drafts.mcp.length ? mcpServers : baseline?.mcpServers != null ? null : undefined,
    secretRows,
  }
}
