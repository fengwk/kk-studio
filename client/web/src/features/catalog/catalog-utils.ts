import { includesSearch, naturalNameCompare } from '@/shared/lib/search-utils'
import type { ResourceModal } from '@/features/catalog/ai-console-types'
import { translate, type TranslationKey } from '@/shared/i18n'
import type { AgentDTO, ModelDTO, ProviderDTO } from '@/shared/api/generated/contracts'

export function resourceTitle(modal: ResourceModal): string {
  if (modal.mode === 'edit') {
    if (modal.kind === 'provider') {
      return translate('ai.catalog.editProviderTitle', { name: modal.name })
    }
    if (modal.kind === 'model') {
      return translate(
        modal.resourceKind === 'GROUP'
          ? 'ai.catalog.editModelGroupTitle'
          : 'ai.catalog.editModelTitle',
        { name: modal.name },
      )
    }
    return translate('ai.catalog.editAgentTitle', { name: modal.name })
  }
  const prefix = translate('ai.catalog.createPrefix')
  if (modal.kind === 'provider') {
    return `${prefix} ${translate('ai.catalog.resourceType.provider')}`
  }
  if (modal.kind === 'model') {
    return `${prefix} ${
      modal.resourceKind === 'GROUP'
        ? translate('ai.catalog.resourceType.modelGroup')
        : translate('ai.catalog.resourceType.model')
    }`
  }
  return `${prefix} ${translate('ai.catalog.resourceType.agent')}`
}

export function filterAgents(agents: AgentDTO[], search: string): AgentDTO[] {
  return agents
    .filter((agent) => includesSearch(`${agent.name} ${agent.environmentName ?? ''}`, search))
    .sort((left, right) => naturalNameCompare(left.name, right.name))
}

export function filterModels(models: ModelDTO[], search: string): ModelDTO[] {
  return models
    .filter((model) => includesSearch(model.name, search))
    .sort((left, right) => naturalNameCompare(left.name, right.name))
}

export function filterProviders(
  providers: ProviderDTO[],
  search: string,
): ProviderDTO[] {
  return providers
    .filter((provider) => includesSearch(provider.name, search))
    .sort((left, right) => naturalNameCompare(left.name, right.name))
}

/**
 * 将已知英文支持诊断映射为本地化提示；未知诊断原样保留。
 */
export function formatCatalogSupportIssue(
  issue: string,
  t?: (key: TranslationKey) => string,
): string {
  const translator = t ?? translate
  if (issue === 'ignored region multiplier') {
    return translator('ai.catalog.catalog.issue.ignoredRegionMultiplier')
  }
  if (issue === 'non-token cost is not included: web_search') {
    return translator('ai.catalog.catalog.issue.nonTokenCostWebSearch')
  }
  return issue
}
