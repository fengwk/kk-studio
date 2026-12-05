import { describe, expect, it } from 'vitest'
import {
  CONFIG_SYNC_GROUPS,
  CONFIG_SYNC_KIND_ORDER,
  configSyncImportMode,
  configSyncKindLabelKey,
  configSyncRefKey,
  configSyncScopeKindCounts,
  configSyncScopeRefs,
  computeExportScope,
} from '@/features/settings/sync/config-sync-utils'
import type { ConfigSyncItem } from '@/shared/api/generated/contracts'
import { CONFIG_SYNC_KIND_VALUES } from '@/shared/api/generated/contracts'

function item(
  kind: ConfigSyncItem['kind'],
  name: string,
  dependencies: ConfigSyncItem['dependencies'] = [],
): ConfigSyncItem {
  return { kind, name, dependencies }
}

const INVENTORY: ConfigSyncItem[] = [
  item('agents', 'reviewer', [
    { kind: 'models', name: 'openai/gpt' },
    { kind: 'providers', name: 'openai' },
  ]),
  item('models', 'openai/gpt', [{ kind: 'providers', name: 'openai' }]),
  item('providers', 'openai'),
  item('environments', 'dev-env'),
]

describe('sync selection grouping', () => {
  // Agent/模型/提供商同组呈现；其余当前同步种类各自成组。
  it('groups only the personal configuration kinds', () => {
    expect(CONFIG_SYNC_GROUPS[0]!.kindKeys).toEqual(['agents', 'models', 'providers'])
    expect(CONFIG_SYNC_GROUPS.slice(1).map((group) => group.kindKeys)).toEqual([
      ['environments'],
      ['plugins'],
    ])
  })

  it('keeps plugin configurations last and covers every generated kind', () => {
    expect(CONFIG_SYNC_KIND_ORDER.at(-1)).toBe('plugins')
    expect(CONFIG_SYNC_GROUPS.at(-1)).toEqual({
      key: 'plugins',
      kindKeys: ['plugins'],
      labelKey: 'settings.sync.kind.plugins',
    })
    expect(configSyncKindLabelKey('plugins')).toBe('settings.sync.kind.plugins')
    expect([...CONFIG_SYNC_KIND_ORDER].sort()).toEqual([...CONFIG_SYNC_KIND_VALUES].sort())
    expect(new Set(CONFIG_SYNC_KIND_ORDER).size).toBe(CONFIG_SYNC_KIND_ORDER.length)
  })
})

describe('configSyncImportMode', () => {
  // 新增项且无跳过项时可直接确认。
  it('returns full when created items have no skips', () => {
    expect(configSyncImportMode({ created: [{ kind: 'providers', name: 'a' }], conflicts: [], skipped: [], credentialsRequired: [] })).toBe('full')
  })

  // 有跳过项时，用户必须明确选择只导入可用配置。
  it('returns partial when created items coexist with skips', () => {
    expect(configSyncImportMode({
      created: [{ kind: 'providers', name: 'a' }],
      conflicts: [],
      skipped: [{ kind: 'agents', name: 'broken', reason: 'unsupported tool' }],
      credentialsRequired: [],
    })).toBe('partial')
  })

  // 只有冲突或跳过项时没有新配置可应用。
  it('returns empty when there are no new items', () => {
    expect(configSyncImportMode({
      created: [],
      conflicts: [{ kind: 'models', name: 'existing' }],
      skipped: [],
      credentialsRequired: [],
    })).toBe('empty')
    expect(configSyncImportMode({ created: [], conflicts: [], skipped: [{ kind: 'agents', name: 'broken', reason: 'unsupported tool' }], credentialsRequired: [] })).toBe('empty')
  })
})

describe('computeExportScope', () => {
  // 直接选择一项时，其全部传递依赖必须进入闭包且只出现一次。
  it('adds transitive dependencies exactly once', () => {
    const scope = computeExportScope(INVENTORY, new Set([configSyncRefKey(INVENTORY[0]!)]))
    expect([...scope].sort()).toEqual(['agents:reviewer', 'models:openai/gpt', 'providers:openai'].sort())
  })

  // 互相引用的 Agent 依赖必须终止，不能无限展开。
  it('terminates on mutually referencing items', () => {
    const cyclic: ConfigSyncItem[] = [
      item('agents', 'a', [{ kind: 'agents', name: 'b' }]),
      item('agents', 'b', [{ kind: 'agents', name: 'a' }]),
    ]
    expect([...computeExportScope(cyclic, new Set(['agents:a']))].sort()).toEqual(['agents:a', 'agents:b'])
  })

  it('returns an empty scope for an empty selection', () => {
    expect(computeExportScope(INVENTORY, new Set()).size).toBe(0)
  })

  it('emits scope refs in inventory order and aggregates counts for known items only', () => {
    const withUnknown: ConfigSyncItem[] = [
      item('agents', 'reviewer', [{ kind: 'providers', name: 'ghost' }]),
      item('providers', 'openai'),
    ]
    const scope = computeExportScope(withUnknown, new Set(['agents:reviewer']))
    expect(configSyncScopeRefs(withUnknown, scope)).toEqual([{ kind: 'agents', name: 'reviewer' }])
    expect(configSyncScopeKindCounts(INVENTORY, computeExportScope(INVENTORY, new Set(['models:openai/gpt'])))).toEqual([
      { kind: 'models', count: 1 },
      { kind: 'providers', count: 1 },
    ])
  })

  // 插件配置仍可作为独立根，并将声明的 Agent 依赖加入闭包。
  it('resolves a plugin closure through its declared agents', () => {
    const withPlugins: ConfigSyncItem[] = [
      item('plugins', 'minimax-mavis', [{ kind: 'agents', name: 'reviewer' }]),
      item('agents', 'reviewer', [{ kind: 'models', name: 'openai/gpt' }]),
      item('models', 'openai/gpt'),
    ]
    const scope = computeExportScope(withPlugins, new Set(['plugins:minimax-mavis']))
    expect([...scope].sort()).toEqual(['agents:reviewer', 'models:openai/gpt', 'plugins:minimax-mavis'])
    expect(configSyncScopeRefs(withPlugins, scope)).toEqual([
      { kind: 'plugins', name: 'minimax-mavis' },
      { kind: 'agents', name: 'reviewer' },
      { kind: 'models', name: 'openai/gpt' },
    ])
    expect(configSyncScopeKindCounts(withPlugins, scope)).toEqual([
      { kind: 'agents', count: 1 },
      { kind: 'models', count: 1 },
      { kind: 'plugins', count: 1 },
    ])
  })
})
