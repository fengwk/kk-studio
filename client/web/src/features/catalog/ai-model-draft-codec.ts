import type { ModelDraft, VariantDraft } from '@/features/catalog/ai-console-types'
import {
  newVariantDraft,
  trimToNull,
} from '@/features/catalog/ai-resource-draft-primitives'
import { DraftError, type ResourceFieldKey } from '@/features/catalog/draft-error'
import { translate, type TranslationKey } from '@/shared/i18n'
import {
  clonePricingDraft,
  emptyModelPricingDraft,
  normalizePricingDraft,
} from '@/features/catalog/model-pricing-draft'
import {
  MODEL_INPUT_MODALITY_VALUES,
  PROMPT_CACHE_RETENTION_VALUES,
} from '@/shared/api/generated/contracts'
import type {
  ModelConfigDTO,
  ModelDTO,
  ModelInputModality,
  ModelLimitDTO,
  ModelVariantDTO,
  ProviderDTO,
  SingleModelCreateDTO,
  SingleModelDTO,
} from '@/shared/api/generated/contracts'

const AGENT_MODEL_MODALITY_SET = new Set<string>(MODEL_INPUT_MODALITY_VALUES)

function isPromptCacheRetention(value: string): value is ModelVariantDTO['promptCacheRetention'] {
  return PROMPT_CACHE_RETENTION_VALUES.some((retention) => retention === value)
}

export function emptyModelDraft(provider?: Pick<ProviderDTO, 'name'> | null): ModelDraft {
  return {
    providerName: provider?.name ?? '',
    name: '',
    modelId: '',
    description: '',
    contextWindow: '128000',
    inputLimit: '',
    maxOutputTokens: '8192',
    tools: true,
    reasoning: false,
    midConversationSystemMessages: false,
    messageLevelEffort: false,
    inputModalities: ['TEXT'],
    pricing: emptyModelPricingDraft(),
    pricingImportNotice: null,
    defaultVariant: 'medium',
    variants: [newVariantDraft({ id: 'medium' })],
  }
}

/** 只借助 JSON.parse 校验语法与根节点；绝不序列化解析后的浮点数。 */
function parseProtocolOptionsJson(
  raw: string | undefined,
  variantId: string,
): string | undefined {
  if (!raw || !raw.trim()) {
    return undefined
  }
  const trimmed = raw.trim()
  if (new TextEncoder().encode(trimmed).length > 65536) {
    throw new DraftError('variants', translate('ai.catalog.validation.protocolOptionsTooLarge'))
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(trimmed)
  } catch {
    throw new DraftError('variants', translate('ai.catalog.validation.protocolOptionsInvalidJson', { id: variantId }))
  }
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
    throw new DraftError('variants', translate('ai.catalog.validation.protocolOptionsNotObject', { id: variantId }))
  }
  return trimmed
}

function parseVariant(variant: ModelVariantDTO): VariantDraft {
  return newVariantDraft({
    id: variant.id,
    reasoningEffort: variant.reasoningEffort == null ? '' : String(variant.reasoningEffort),
    protocolOptionsJson: variant.protocolOptionsJson ?? '',
    promptCacheRetention: variant.promptCacheRetention,
  })
}

export function toModelDraft(model: ModelDTO): ModelDraft {
  if (model.type !== 'MODEL') {
    throw new Error(`${model.name} is not a single model`)
  }
  const config = model.config
  // A MODEL always has configuration and a default variant; pricing is nullable for unpriced models.
  if (!config || !config.defaultVariant) {
    throw new Error(`MODEL ${model.name} is missing config`)
  }

  return {
    providerName: model.providerName ?? '',
    name: model.name,
    modelId: model.modelId ?? '',
    description: model.description || '',
    contextWindow: String(config.limit.context),
    inputLimit: config.limit.input == null ? '' : String(config.limit.input),
    maxOutputTokens: String(config.limit.output),
    tools: config.abilities.tools,
    reasoning: config.abilities.reasoning,
    midConversationSystemMessages: config.abilities.midConversationSystemMessages,
    messageLevelEffort: config.abilities.messageLevelEffort,
    inputModalities: [...config.abilities.inputModalities],
    defaultVariant: config.defaultVariant,
    variants: config.variants.map(parseVariant),
    pricing: clonePricingDraft(config.pricing),
    pricingImportNotice: null,
  }
}

const MAX_TOKEN_LIMIT = 2147483647
const MAX_VARIANT_ID_LENGTH = 64

function requireTokenLimit(value: string, field: ResourceFieldKey, key: TranslationKey): number {
  const normalized = value.trim()
  const parsed = Number(normalized)
  if (!/^[1-9]\d*$/.test(normalized) || parsed > MAX_TOKEN_LIMIT) {
    throw new DraftError(field, translate(key))
  }
  return parsed
}

function normalizeModalities(values: ReadonlyArray<ModelInputModality>): ModelInputModality[] {
  const seen = new Set<ModelInputModality>()
  for (const value of values) {
    if (!AGENT_MODEL_MODALITY_SET.has(value) || seen.has(value)) {
      throw new DraftError('inputModalities', translate('ai.catalog.validation.inputModality'))
    }
    seen.add(value)
  }
  if (seen.size === 0) {
    throw new DraftError('inputModalities', translate('ai.catalog.validation.inputModality'))
  }
  return [...values]
}

function serializeVariants(
  variants: VariantDraft[],
  reasoningEnabled = true,
): ModelVariantDTO[] {
  if (variants.length === 0) {
    throw new DraftError('variants', translate('ai.catalog.validation.variantAddOne'))
  }
  const ids = new Set<string>()
  return variants.map((variant) => {
    const id = variant.id.trim()
    if (!id) {
      throw new DraftError('variants', translate('ai.catalog.validation.variantAddOne'))
    }
    if (id.length > MAX_VARIANT_ID_LENGTH) {
      throw new DraftError('variants', translate('ai.catalog.validation.variantIdLength'))
    }
    if (ids.has(id)) {
      throw new DraftError('variants', translate('ai.catalog.validation.variantDuplicate'))
    }
    ids.add(id)

    if (!isPromptCacheRetention(variant.promptCacheRetention)) {
      throw new DraftError('variants', translate('ai.catalog.validation.promptCacheRetention'))
    }
    const payload: ModelVariantDTO = {
      id,
      promptCacheRetention: variant.promptCacheRetention,
    }
    const reasoningEffort = variant.reasoningEffort.trim()
    if (reasoningEnabled && reasoningEffort) {
      if (reasoningEffort.length > 64) {
        throw new DraftError('variants', translate('ai.catalog.validation.reasoningEnabled'))
      }
      payload.reasoningEffort = reasoningEffort
    }
    const protocolOptionsJson = parseProtocolOptionsJson(variant.protocolOptionsJson, id)
    if (protocolOptionsJson !== undefined) {
      payload.protocolOptionsJson = protocolOptionsJson
    }
    return payload
  })
}

function buildModelConfig(draft: ModelDraft): ModelConfigDTO {
  const contextWindow = requireTokenLimit(
    draft.contextWindow, 'contextWindow', 'ai.catalog.validation.contextWindow',
  )
  const maxOutputTokens = requireTokenLimit(
    draft.maxOutputTokens, 'maxOutputTokens', 'ai.catalog.validation.maxOutput',
  )
  if (maxOutputTokens > contextWindow) {
    throw new DraftError('maxOutputTokens', translate('ai.catalog.validation.maxOutputContext'))
  }
  // 空白表示未设置：wire 上省略 limit.input，交给后端按“只受上下文窗口约束”处理。
  const inputLimitValue = draft.inputLimit.trim()
  const inputLimit = inputLimitValue
    ? requireTokenLimit(inputLimitValue, 'inputLimit', 'ai.catalog.validation.inputLimit')
    : undefined
  if (inputLimit !== undefined && inputLimit > contextWindow) {
    throw new DraftError('inputLimit', translate('ai.catalog.validation.inputLimitContext'))
  }
  const modalities = normalizeModalities(draft.inputModalities)

  const variants = serializeVariants(draft.variants, draft.reasoning)
  const defaultVariant = draft.defaultVariant.trim()
  if (!defaultVariant || !variants.some((variant) => variant.id === defaultVariant)) {
    throw new DraftError('defaultVariant', translate('ai.catalog.validation.defaultVariant'))
  }

  const limit: ModelLimitDTO =
    inputLimit === undefined
      ? { context: contextWindow, output: maxOutputTokens }
      : { context: contextWindow, input: inputLimit, output: maxOutputTokens }

  const pricing = normalizePricingDraft(draft.pricing)
  return {
    limit,
    abilities: {
      tools: draft.tools,
      reasoning: draft.reasoning,
      midConversationSystemMessages: draft.midConversationSystemMessages,
      messageLevelEffort: draft.messageLevelEffort,
      inputModalities: modalities,
    },
    pricing: pricing ?? null,
    defaultVariant,
    variants,
  }
}

/** MODEL 的完整可编辑属性：创建与 PUT 都整体替换，Provider 是必填属性而不是路径身份。 */
export function toEditableModel(draft: ModelDraft): SingleModelCreateDTO {
  const providerName = draft.providerName.trim()
  if (!providerName) {
    throw new DraftError('providerName', translate('ai.catalog.validation.provider'))
  }
  const name = trimToNull(draft.name)
  if (!name) {
    throw new DraftError('name', translate('ai.catalog.validation.modelName'))
  }
  const modelId = trimToNull(draft.modelId)
  if (!modelId) {
    throw new DraftError('modelId', translate('ai.catalog.validation.modelId'))
  }
  return {
    name,
    type: 'MODEL',
    description: trimToNull(draft.description),
    providerName,
    modelId,
    config: buildModelConfig(draft),
  }
}

function asSingleModel(model?: ModelDTO | null): SingleModelDTO | null {
  return model?.type === 'MODEL' ? model : null
}

export function extractVariantIdsFromModel(model?: ModelDTO | null): string[] {
  return asSingleModel(model)?.config.variants.map((variant) => variant.id) ?? []
}

export function extractDefaultVariantFromModel(model?: ModelDTO | null): string {
  return asSingleModel(model)?.config.defaultVariant ?? ''
}

export function extractContextWindow(model?: ModelDTO | null): number | undefined {
  return asSingleModel(model)?.config.limit.context
}

export function extractMaxOutputTokens(model?: ModelDTO | null): number | undefined {
  return asSingleModel(model)?.config.limit.output
}
