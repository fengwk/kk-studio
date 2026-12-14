import { expect, it } from 'vitest'
import { EnvironmentConfigValidationError, mcpSecretPatch, validateDaemonConfig } from './environment-config-codec'
import type { DaemonConfigDTO } from '@/shared/api/generated/contracts'
import { lspDraft, mcpDraft, serverConfig, serverDrafts, type ServerDrafts } from './environment-server-drafts'

type McpServer = NonNullable<DaemonConfigDTO['mcpServers']>[string]

const mcpServer = (server: Pick<McpServer, 'type'> & Partial<McpServer>): McpServer => ({
  enabled: true,
  description: null,
  timeoutSeconds: null,
  cwd: null,
  includeTools: [],
  excludeTools: [],
  ...server,
})

const baseline = { builtinAgentsMdPaths: ['~/.agents/AGENTS.md'], mcpServers: { local: mcpServer({
  type: 'stdio', command: 'node', args: ['my server.js'], secretConfigured: { 'env.API_KEY': true },
}) } } satisfies DaemonConfigDTO

function patch(drafts: ServerDrafts) {
  const { secretRows, mcpServers } = serverConfig(drafts, baseline)
  return mcpSecretPatch(secretRows, validateDaemonConfig({ builtinAgentsMdPaths: ['~/.agents/AGENTS.md'], mcpServers }).mcpServers)
}

it('turns empty LSP off and clears MCP only if previously configured', () => {
  const empty = serverDrafts()
  expect(serverConfig(empty).lsp).toBeNull()
  expect(serverConfig(empty).mcpServers).toBeUndefined()
  expect(serverConfig(empty, baseline).mcpServers).toBeNull()
  expect(patch(empty)).toBeUndefined()
})

it('preserves server order and maps command errors to the offending server', () => {
  const drafts = serverDrafts()
  drafts.lsp.push(lspDraft(0, 'z'), lspDraft(1, 'a'))
  expect(Object.keys(serverConfig(drafts).lsp!.servers)).toEqual(['z', 'a'])
  drafts.lsp[1]!.command = 'unfinished "'
  expect(() => serverConfig(drafts)).toThrow('daemonConfig.lsp.servers.a.command')
})

it('rejects duplicate IDs in either section instead of overwriting a server', () => {
  expect(() => serverConfig({ lsp: [lspDraft(0, 'a'), lspDraft(1, 'a')], mcp: [] })).toThrow(EnvironmentConfigValidationError)
  expect(() => serverConfig({ mcp: [mcpDraft(0, 'a'), mcpDraft(1, 'a')], lsp: [] })).toThrow(EnvironmentConfigValidationError)
})

it('keeps saved credentials unless a replacement is entered', () => {
  const drafts = serverDrafts(baseline)
  expect(patch(drafts)).toBeUndefined()
  expect(serverConfig(drafts).mcpServers).toEqual({ local: {
    type: 'stdio', command: 'node', args: ['my server.js'], enabled: true, description: null,
    timeoutSeconds: null, cwd: null, includeTools: [], excludeTools: [],
  } })
  drafts.mcp[0]!.credentials[0]!.value = 'replacement'
  expect(patch(drafts)).toEqual({ local: { env: { API_KEY: { operation: 'SET', value: 'replacement' } } } })
})

it.each(['remove', 'switch', 'recreate with another type', 'recreate with the same type'])('clears saved keys after %s', (action) => {
  const drafts = serverDrafts(baseline)
  if (action.startsWith('recreate')) drafts.mcp = [mcpDraft(1, 'local')]
  const local = drafts.mcp[0]!
  if (action === 'remove') local.credentials = []
  // The recreated card shows no saved keys, so none may survive hidden on the server.
  else if (action === 'recreate with the same type') local.command = 'node'
  else {
    local.type = 'http'
    local.url = 'https://example.org/mcp'
  }
  expect(patch(drafts)).toEqual({ local: { env: { API_KEY: { operation: 'CLEAR' } } } })
})

it('round-trips extended public fields without dropping disabled configuration', () => {
  const lsp = { command: ['jdtls'], extensions: ['.java'], rootMarkers: [], firstMatchMarkers: [],
    enabled: false, env: { JAVA_HOME: '/opt/java' } }
  const mcp = { ...baseline.mcpServers.local, enabled: false, description: 'Search', timeoutSeconds: 30,
    cwd: '~/repo', includeTools: ['search'], excludeTools: ['write'] }
  const drafts = serverDrafts({ builtinAgentsMdPaths: ['~/.agents/AGENTS.md'], lsp: { servers: { java: lsp } }, mcpServers: { local: mcp } })
  const { lsp: converted, mcpServers, secretRows } = serverConfig(drafts, baseline)
  expect(converted?.servers.java).toEqual(lsp)
  expect(mcpServers?.local).toEqual({ ...mcp, secretConfigured: undefined })
  expect(secretRows).toEqual([])
})

it('rejects repeated LSP environment keys before constructing the DTO', () => {
  const draft = lspDraft(0, 'java')
  draft.env = [{ id: 0, key: 'LANG', value: 'C' }, { id: 1, key: 'LANG', value: 'en_US' }]
  expect(() => serverConfig({ lsp: [draft], mcp: [] })).toThrow('daemonConfig.lsp.servers.java.env.LANG')
})

it.each([['OTHER', ''], ['', 'value'], ['API_KEY', 'value']])('rejects incomplete or duplicate new key %s', (key, value) => {
  const drafts = serverDrafts(baseline)
  drafts.mcp[0]!.credentials.push({ id: 1, kind: 'env', key, value })
  expect(() => patch(drafts)).toThrow('mcpSecretPatch.local.1')
})
