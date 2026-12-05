import type { AgentDraft, ModelDraft } from '@/features/catalog/ai-console-types'
import type { ModelDTO, ProviderDTO } from '@/shared/api/generated/contracts'
import {
  resolvePreferredVariant,
  trimValue,
  variantOptionsFromDraft,
} from '@/features/catalog/ai-draft-variant-options'

export { variantOptionsFromDraft } from '@/features/catalog/ai-draft-variant-options'

export function normalizeModelDraftDefaultVariant(draft: ModelDraft): ModelDraft {
  const defaultVariant = resolvePreferredVariant(
    draft.defaultVariant,
    variantOptionsFromDraft(draft.variants),
  )
  return defaultVariant === draft.defaultVariant ? draft : { ...draft, defaultVariant }
}

export function normalizeCreateModelDraftProvider(
  draft: ModelDraft,
  providers: ProviderDTO[],
  preferredProviderName?: string | null,
): ModelDraft {
  const currentProviderName = trimValue(draft.providerName)
  if (currentProviderName && providers.some((provider) => provider.name === currentProviderName)) {
    return draft
  }

  const preferred = trimValue(preferredProviderName)
  if (preferred && providers.some((provider) => provider.name === preferred)) {
    return preferred === draft.providerName ? draft : { ...draft, providerName: preferred }
  }

  const fallbackProviderName = providers[0]?.name ?? ''
  if (!fallbackProviderName || fallbackProviderName === draft.providerName) {
    return draft
  }
  return { ...draft, providerName: fallbackProviderName }
}

/**
 * 编辑模式持有持久化的 provider 身份。provider 列表仅作为展示来源，当 provider 被删除或不在当前页面时，
 * 其中可能不含该不可变身份。
 */
export function normalizeEditModelDraftProvider(
  draft: ModelDraft,
  immutableProviderName: string,
): ModelDraft {
  return draft.providerName === immutableProviderName
    ? draft
    : { ...draft, providerName: immutableProviderName }
}

export function normalizeAgentDraftDefaultVariant(draft: AgentDraft, _models: ModelDTO[]): AgentDraft {
  const defaultModelId = trimValue(draft.defaultModelId)
  const variant = trimValue(draft.variant)
  return defaultModelId === draft.defaultModelId && variant === draft.variant
    ? draft
    : { ...draft, defaultModelId, variant }
}

export function normalizeCreateAgentDraftSelection(
  draft: AgentDraft,
  models: ModelDTO[],
  preferredModel?: string | null,
): AgentDraft {
  if (models.some((model) => model.id === draft.defaultModelId)) {
    return normalizeAgentDraftDefaultVariant(draft, models)
  }
  const preferredValue = preferredModel?.trim()
  const preferred = preferredValue
    ? models.find((model) => model.id === preferredValue || model.name === preferredValue)
    : undefined
  const fallback = preferred ?? models[0]
  return normalizeAgentDraftDefaultVariant(
    {
      ...draft,
      defaultModelId: fallback?.id ?? '',
      variant: fallback?.id === draft.defaultModelId ? draft.variant : '',
    },
    models,
  )
}

export function applyAgentModelSelection(
  draft: AgentDraft,
  modelId: string,
  models: ModelDTO[],
): AgentDraft {
  const selectedModel = models.find((item) => item.id === modelId)
  return {
    ...draft,
    defaultModelId: modelId,
    variant: selectedModel?.type === 'GROUP' || modelId !== draft.defaultModelId ? '' : draft.variant,
  }
}
