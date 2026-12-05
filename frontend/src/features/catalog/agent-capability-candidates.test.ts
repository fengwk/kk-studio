import { describe, expect, it } from 'vitest'
import {
  buildPermissionToolCandidates,
  buildSubagentCandidates,
  buildToolCandidates,
  withSelectedOrphans,
} from '@/features/catalog/agent-capability-candidates'
import type {
  AgentDTO,
  ToolCatalogEntryDTO,
} from '@/shared/api/generated/contracts'

function agent(name: string, description: string | null, archived = false): AgentDTO {
  const id = name === 'helper' ? '00000000-0000-4000-8000-000000000001' : '00000000-0000-4000-8000-000000000002'
  return {
    id, name, description, driver: 'builtin', systemPrompt: null, defaultModelId: null,
    variant: null, tools: [], skills: [], subagentIds: [], runtime: null, model: null,
    effort: null, nativeAgent: null, launchArgs: [], archived, sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0,
  }
}

function tool(name: string, description: string): ToolCatalogEntryDTO {
  return { name, description, provider: { kind: 'BUILTIN', id: 'builtin', name: 'Built-in' } }
}

describe('agent-capability-candidates', () => {
  it('stores tool names as values and names', () => {
    const tools = [
      tool('shell', 'shell'),
      tool('shell', 'duplicate'),
      tool('read', 'files'),
    ]

    expect(buildToolCandidates(tools)).toEqual([
      { value: 'shell', name: 'shell', description: 'shell', group: 'BUILTIN' },
      { value: 'read', name: 'read', description: 'files', group: 'BUILTIN' },
    ])
    expect(buildToolCandidates(tools).map((item) => item.name)).toEqual(['shell', 'read'])
    expect(buildToolCandidates(tools)[0]).not.toHaveProperty('source')
  })

  it('keeps permission candidates keyed by tool name', () => {
    const tools = [
      tool('read', 'files'),
      tool('custom_read', 'custom files'),
      tool('read', 'duplicate name'),
    ]

    expect(buildPermissionToolCandidates(tools).map((item) => item.name)).toEqual([
      'read',
      'custom_read',
    ])
    expect(buildPermissionToolCandidates(tools)[0]).toEqual({
      value: 'read',
      name: 'read',
      description: 'files',
    })
    expect(tools[0]).not.toHaveProperty('source')
  })

  it('builds UUID-keyed subagent candidates and excludes archived Agents', () => {
    expect(
      buildSubagentCandidates([
        agent('helper', 'runs isolated tasks'),
        agent('writer', null),
        agent('helper', 'duplicate'),
        agent('hidden', 'archived', true),
        agent('  ', 'blank name'),
      ]),
    ).toEqual([
      { value: '00000000-0000-4000-8000-000000000001', name: 'helper', description: 'runs isolated tasks' },
      { value: '00000000-0000-4000-8000-000000000002', name: 'writer', description: null },
    ])
  })

  it('retains selected orphans for tools/subagents without overwriting available candidates', () => {
    const candidates = [
      { value: 'shell', name: 'shell', description: 'shell' },
      { value: 'read', name: 'read', description: null },
    ]

    expect(withSelectedOrphans(candidates, ['shell', 'missing', '  '])).toEqual([
      { value: 'shell', name: 'shell', description: 'shell' },
      { value: 'read', name: 'read', description: null },
      {
        value: 'missing',
        name: 'missing',
        description: null,
        offline: true,
        missing: true,
      },
    ])
  })
})
