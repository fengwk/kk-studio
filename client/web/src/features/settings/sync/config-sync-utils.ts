import { errorDetailMessage } from '@/shared/lib/user-facing-error'
import type { TranslationKey } from '@/shared/i18n'
import type {
  ConfigSyncImportCheckDTO,
  ConfigSyncItem,
  ConfigSyncKind,
  ConfigSyncRef,
} from '@/shared/api/generated/contracts'

export interface ConfigSyncKindGroup {
  key: string
  kindKeys: ConfigSyncKind[]
  labelKey: TranslationKey
}

/** 依赖链同组，引用方排在依赖项之前。 */
export const CONFIG_SYNC_GROUPS: ConfigSyncKindGroup[] = [
  {
    key: 'agentsModels',
    kindKeys: ['agents', 'models', 'providers'],
    labelKey: 'settings.sync.group.agentsModels',
  },
  {
    key: 'environments',
    kindKeys: ['environments', 'mcpServers', 'skillPackages'],
    labelKey: 'settings.sync.group.environments',
  },
  { key: 'plugins', kindKeys: ['plugins'], labelKey: 'settings.sync.kind.plugins' },
]

/** 摘要与选择列表使用同一展示顺序。 */
export const CONFIG_SYNC_KIND_ORDER: readonly ConfigSyncKind[] = CONFIG_SYNC_GROUPS.flatMap(
  (group) => group.kindKeys,
)

export function configSyncKindLabelKey(kind: ConfigSyncKind): TranslationKey {
  return `settings.sync.kind.${kind}`
}

/** 引用在库存/选择集合中的稳定键：种类与业务名组合，避免同名跨种类冲突。 */
export function configSyncRefKey(ref: ConfigSyncRef): string {
  return `${ref.kind}:${ref.name}`
}

function indexConfigSyncItems(
  items: ConfigSyncItem[],
): Map<string, ConfigSyncItem> {
  return new Map(items.map((item) => [configSyncRefKey(item), item]))
}

/**
 * 计算实际导出闭包：从直接选择出发，沿库存依赖做去重 BFS。
 * visited 集同时充当结果集，保证互相引用的 Agent 等环路必然终止。
 */
export function computeExportScope(
  items: ConfigSyncItem[],
  directlySelected: ReadonlySet<string>,
): Set<string> {
  const byKey = indexConfigSyncItems(items)
  const scope = new Set<string>()
  const queue = [...directlySelected]
  while (queue.length > 0) {
    const key = queue.shift()!
    if (scope.has(key)) {
      continue
    }
    scope.add(key)
    const item = byKey.get(key)
    if (item == null) {
      continue
    }
    for (const dependency of item.dependencies) {
      const dependencyKey = configSyncRefKey(dependency)
      if (!scope.has(dependencyKey)) {
        queue.push(dependencyKey)
      }
    }
  }
  return scope
}

/** 按库存顺序把给定引用集合整理成请求引用；不在此集合内的依赖由后端按权威配置补齐。 */
export function configSyncScopeRefs(
  items: ConfigSyncItem[],
  scope: ReadonlySet<string>,
): ConfigSyncRef[] {
  return items
    .filter((item) => scope.has(configSyncRefKey(item)))
    .map((item) => ({ kind: item.kind, name: item.name }))
}

/** 后端说明的具体原因优先，否则使用本地兜底文案。 */
export function configSyncErrorMessage(error: unknown, fallback: string): string {
  return errorDetailMessage(error) ?? fallback
}

/**
 * 预检查结果的导入能力：
 * - `full`：存在新增项且无跳过项，直接确认导入；
 * - `partial`：存在新增项但也有跳过项，必须由用户显式选择仅导入可用配置；
 * - `empty`：没有可执行项，不提供执行按钮。
 */
export type ConfigSyncImportMode = 'full' | 'partial' | 'empty'

export function configSyncImportMode(preview: ConfigSyncImportCheckDTO): ConfigSyncImportMode {
  if (preview.created.length === 0) {
    return 'empty'
  }
  return preview.skipped.length > 0 ? 'partial' : 'full'
}

/** 按种类统计闭包条目数，仅返回有内容的种类，用于展示实际导出范围。 */
export function configSyncScopeKindCounts(
  items: ConfigSyncItem[],
  scope: ReadonlySet<string>,
): Array<{ kind: ConfigSyncKind; count: number }> {
  return CONFIG_SYNC_KIND_ORDER
    .map((kind) => ({
      kind,
      count: items.filter(
        (item) => item.kind === kind && scope.has(configSyncRefKey(item)),
      ).length,
    }))
    .filter((entry) => entry.count > 0)
}
