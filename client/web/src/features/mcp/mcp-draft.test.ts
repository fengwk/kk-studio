import type { McpServerDTO } from '@/shared/api/generated/contracts'
import { expect, it } from 'vitest'
import { mcpDraft, serverConfig } from './mcp-draft'

const baseline: McpServerDTO = {
  id: '12', name: 'local', version: '0', secretConfigured: { 'env.API_KEY': true },
  config: { type: 'stdio', command: 'node', args: ['my server.js'], enabled: false, description: 'Search',
    cwd: '~/repo', timeoutSeconds: 30, includeTools: ['search'], excludeTools: ['write'] },
}

it('round-trips disabled servers and keeps credentials across rename without sending placeholders', () => {
  const draft = mcpDraft(baseline)
  draft.name = 'local.new'
  expect(serverConfig(draft)).toEqual({ name: draft.name, config: baseline.config })
  draft.credentials[0]!.value = 'replacement'
  expect(serverConfig(draft)).toEqual({ name: draft.name, config: baseline.config,
    secretPatch: { env: { API_KEY: { operation: 'SET', value: 'replacement' } } } })
})

it('clears removed keys and never sends hidden edits across transport changes', () => {
  const draft = mcpDraft(baseline)
  const env = { API_KEY: { operation: 'CLEAR' } }
  expect(serverConfig({ ...draft, credentials: [] }).secretPatch).toEqual({ env })
  draft.credentials[0]!.value = 'hidden'
  draft.credentials.push({ id: 1, kind: 'headers', key: 'X.Key', value: 'new' })
  const data = serverConfig({ ...draft, type: 'http', url: 'https://example.org/mcp' })
  expect(data.secretPatch).toEqual({ env, headers: { 'X.Key': { operation: 'SET', value: 'new' } } })
  expect(data.config).not.toHaveProperty('command')
})

it.each([['OTHER', ''], ['', 'value'], ['API_KEY', 'value']])('rejects incomplete or duplicate new key %s', (key, value) => {
  const draft = mcpDraft(baseline)
  draft.credentials.push({ id: 1, kind: 'env', key, value })
  expect(() => serverConfig(draft)).toThrow(/^Invalid secretPatch.1$/)
})

it('rejects masked, padded, control and oversized replacement credentials', () => {
  const draft = mcpDraft(baseline)
  for (const value of ['••••', ' padded', 'a\tb', '汉'.repeat(1366)]) {
    draft.credentials[0]!.value = value
    expect(() => serverConfig(draft)).toThrow(/^Invalid secretPatch.0$/)
  }
})

it('reports only field paths on invalid names, commands and URLs', () => {
  const draft = mcpDraft(baseline)
  expect(() => serverConfig({ ...draft, name: 'invalid name' })).toThrow(/^Invalid name$/)
  expect(() => serverConfig({ ...draft, command: 'unfinished "' })).toThrow(/^Invalid config.command$/)
  for (const url of ['https://user@host', 'https://host?a=b', 'https://host#fragment', 'https://host:65536']) {
    expect(() => serverConfig({ ...draft, type: 'http', url })).toThrow(/^Invalid config.url$/)
  }
})
