import type { DaemonConfigDTO, DaemonLspServerConfiguration, DaemonMcpServerConfiguration } from '@/shared/api/generated/contracts'
import { formatCommandLine, splitCommandLine } from './command-line'
import { EnvironmentConfigValidationError, type McpSecretDraft } from './environment-config-codec'

export function lspDraft(uid: number, name = '', server?: DaemonLspServerConfiguration) {
  return {
    uid, name, command: formatCommandLine(server?.command ?? []),
    extensions: server?.extensions ?? [], rootMarkers: server?.rootMarkers ?? [],
    firstMatchMarkers: server?.firstMatchMarkers ?? [], enabled: server?.enabled ?? true,
    env: Object.entries(server?.env ?? {}).map(([key, value], id) => ({ id, key, value })),
  }
}

export type EnvironmentVariable = { id: number; key: string; value: string }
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
    lsp: Object.entries(config?.lsp?.servers ?? {}).map(([name, server], index) => lspDraft(index, name, server)),
    mcp: Object.entries(config?.mcpServers ?? {}).map(([name, server], index) => mcpDraft(index, name, server)),
  }
}

export type ServerDrafts = ReturnType<typeof serverDrafts>

function commandParts(text: string, path: string) {
  try {
    return splitCommandLine(text)
  } catch (error) {
    if (!(error instanceof SyntaxError)) throw error
    throw new EnvironmentConfigValidationError(`${path}.command`)
  }
}

function environmentVariables(rows: EnvironmentVariable[], path: string): Record<string, string> {
  const env: Record<string, string> = Object.create(null)
  for (const { key, value } of rows) {
    if (Object.hasOwn(env, key)) throw new EnvironmentConfigValidationError(`${path}.${key}`)
    env[key] = value
  }
  return env
}

export function serverConfig(drafts: ServerDrafts, baseline?: DaemonConfigDTO) {
  const servers: Record<string, DaemonLspServerConfiguration> = Object.create(null)
  for (const { name, command, extensions, rootMarkers, firstMatchMarkers, enabled, env } of drafts.lsp) {
    const path = `daemonConfig.lsp.servers.${name}`
    if (Object.hasOwn(servers, name)) throw new EnvironmentConfigValidationError(path)
    servers[name] = {
      command: commandParts(command, path), extensions, rootMarkers, firstMatchMarkers, enabled,
      env: environmentVariables(env, `${path}.env`),
    }
  }

  const mcpServers: Record<string, DaemonMcpServerConfiguration> = Object.create(null)
  const secretRows: McpSecretDraft[] = []
  for (const { name, saved, type, command, url, credentials, savedKeys, enabled, description, cwd, timeoutSeconds, includeTools, excludeTools } of drafts.mcp) {
    const path = `daemonConfig.mcpServers.${encodeURIComponent(name)}`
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
      if (keys.has(key.trim())) throw new EnvironmentConfigValidationError(`mcpSecretPatch.${name}.${id}`)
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
    lsp: drafts.lsp.length ? { servers } : null,
    mcpServers: drafts.mcp.length ? mcpServers : baseline?.mcpServers != null ? null : undefined,
    secretRows,
  }
}
