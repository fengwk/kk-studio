import { describe, expect, it } from 'vitest'
import { emptyAgentDraft } from '@/features/catalog/ai-agent-draft-codec'
import type { AgentDraft } from '@/features/catalog/ai-console-types'
import {
  applyAgentModelSelection,
  normalizeCreateAgentDraftSelection,
  normalizeCreateModelDraftProvider,
  normalizeAgentDraftDefaultVariant,
  normalizeEditModelDraftProvider,
  normalizeModelDraftDefaultVariant,
  variantOptionsFromDraft,
} from '@/features/catalog/ai-draft-normalizers'
import { variantOptionsFromModel } from '@/shared/lib/model-variant-options'
import { emptyModelDraft } from '@/features/catalog/ai-model-draft-codec'
import { newVariantDraft } from '@/features/catalog/ai-resource-draft-primitives'
import type {
  ModelConfigDTO,
  SingleModelDTO,
  ModelVariantDTO,
  ProviderDTO,
} from '@/shared/api/generated/contracts'

const v = (id: string): ModelVariantDTO => ({ id, promptCacheRetention: 'NONE' })

function modelConfig(overrides: Partial<ModelConfigDTO> = {}): ModelConfigDTO {
  return {
    limit: { context: 128000, output: 8192 },
    abilities: { tools: true, reasoning: false, midConversationSystemMessages: false, messageLevelEffort: false, inputModalities: ['TEXT'] },
    pricing: {
      base: { input: '0', output: '0', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {}, reasoning: null },
      rules: [],
      changes: []
    },
    defaultVariant: 'default',
    variants: [v('default')],
    ...overrides,
  }
}

function model(overrides: Partial<SingleModelDTO>): SingleModelDTO {
  const modelName = overrides.name ?? 'MiniMax-M2.7'
  const ids: Record<string, string> = {
    'MiniMax-M2.7': '00000000-0000-4000-8000-000000000001',
    'Claude-Sonnet-4.5': '00000000-0000-4000-8000-000000000002',
    'different-model': '00000000-0000-4000-8000-000000000003',
    'original-model': '00000000-0000-4000-8000-000000000004',
  }
  return {
    id: overrides.id ?? ids[modelName] ?? '00000000-0000-4000-8000-000000000005',
    providerName: 'minimax',
    type: 'MODEL',
    name: 'MiniMax-M2.7',
    modelId: 'minimax-m2.7',
    description: null,
    config: modelConfig(),
    version: '1',
    createdAt: 1781920800,
    updatedAt: 1781920800,
    ...overrides,
  }
}

function provider(name: string): ProviderDTO {
  return {
    id: `00000000-0000-4000-8000-${name === 'anthropic' ? '000000000002' : '000000000001'}`,
    name,
    description: null,
    providerType: 'openai',
    promptCacheRetentions: ['NONE', 'SHORT', 'LONG'],
    baseUrl: null,
    credential: { configured: true },
    modelCallTimeoutMillis: '1800000',
    modelCallIdleTimeoutMillis: '120000',
    version: '1',
    createdAt: 0,
    updatedAt: 0,
    modelHttpRetryStatusCodes: null,
  }
}

describe('ai-draft-normalizers', () => {
  /** variant 选项必须使用 config.variants[].id 并保留首次出现的顺序。 */
  it('builds variant options from drafts and models', () => {
    expect(
      variantOptionsFromDraft(
        [
          newVariantDraft({ id: ' default ' }),
          newVariantDraft({ id: 'creative' }),
          newVariantDraft({ id: 'creative' }),
        ],
      ),
    ).toEqual(['default', 'creative'])

    expect(variantOptionsFromDraft([newVariantDraft({ id: '   ' })])).toEqual([])

    expect(
      variantOptionsFromModel(
        model({
          config: modelConfig({
            defaultVariant: 'creative',
            variants: [v('creative'), v('precise')],
          }),
        }),
      ),
    ).toEqual(['creative', 'precise'])
    expect(
      variantOptionsFromModel(
        model({
          config: modelConfig({
            variants: [v('creative'), v('precise')],
          }),
        }),
      ),
    ).toEqual(['creative', 'precise'])
  })

  /** 无效的已选 variant 回退到每个 model config 的有效默认值。 */
  it('normalizes model and agent default variants', () => {
    const normalizedModel = normalizeModelDraftDefaultVariant({
      ...emptyModelDraft(),
      defaultVariant: 'missing',
      variants: [newVariantDraft({ id: 'default' }), newVariantDraft({ id: 'creative' })],
    })
    expect(normalizedModel.defaultVariant).toBe('default')

    const normalizedAgent = normalizeAgentDraftDefaultVariant(
      {
        ...emptyAgentDraft(),
        name: 'assistant',
        defaultModelId: '00000000-0000-4000-8000-000000000002',
        variant: 'missing',
      },
      [
        model({
          providerName: 'anthropic',
          name: 'Claude-Sonnet-4.5',
          config: {
            ...modelConfig(),
            defaultVariant: 'precise',
            variants: [v('creative'), v('precise')],
          },
        }),
      ],
    )
    expect(normalizedAgent.defaultModelId).toBe('00000000-0000-4000-8000-000000000002')
    expect(normalizedAgent.variant).toBe('missing')

    expect(
      normalizeAgentDraftDefaultVariant(
        {
          ...emptyAgentDraft(),
          defaultModelId: 'missing',
          variant: '   ',
        },
        [],
      ).variant,
    ).toBe('')
  })

  /** 切换 model 时，Agent variant 也同步切换为新 model 的 defaultVariant。 */
  it('syncs agent variant when model selection changes', () => {
    const draft: AgentDraft = {
      ...emptyAgentDraft(),
      name: 'assistant',
      defaultModelId: '00000000-0000-4000-8000-000000000001',
      variant: 'default',
    }
    const models = [
      model({
        providerName: 'minimax',
        name: 'MiniMax-M2.7',
        config: modelConfig({
          defaultVariant: 'default',
          variants: [v('default')],
        }),
      }),
      model({
        providerName: 'anthropic',
        name: 'Claude-Sonnet-4.5',
        config: modelConfig({
          defaultVariant: 'creative',
          variants: [v('creative'), v('precise')],
        }),
      }),
    ]

    expect(applyAgentModelSelection(draft, '00000000-0000-4000-8000-000000000002', models)).toMatchObject({
      defaultModelId: '00000000-0000-4000-8000-000000000002',
      variant: '',
    })
    expect(applyAgentModelSelection(draft, 'unknown', models)).toMatchObject({
      defaultModelId: 'unknown',
    })
  })

  /** 新建模式下的 provider 标准化在现有草稿的 provider 匹配时予以保留。 */
  it('preserves a valid existing provider on the draft', () => {
    const draft = { ...emptyModelDraft(), providerName: 'minimax' }
    const providers = [provider('minimax'), provider('anthropic')]
    const result = normalizeCreateModelDraftProvider(draft, providers)
    expect(result).toBe(draft)
  })

  /** 新建模式可回退到首选名称，再回退到 providers[0]。 */
  it('falls back to preferred provider name, then to first provider', () => {
    const draft = { ...emptyModelDraft(), providerName: '' }
    const providers = [provider('minimax'), provider('anthropic')]

    const withPreferred = normalizeCreateModelDraftProvider(draft, providers, 'anthropic')
    expect(withPreferred.providerName).toBe('anthropic')

    const withFallback = normalizeCreateModelDraftProvider(draft, providers, 'missing-name')
    expect(withFallback.providerName).toBe('minimax')

    const withNoProviders = normalizeCreateModelDraftProvider(draft, [])
    expect(withNoProviders.providerName).toBe('')
  })

  it('keeps an edit model provider identity even when it is not loaded', () => {
    const draft = { ...emptyModelDraft(), providerName: 'first-loaded-provider' }
    const result = normalizeEditModelDraftProvider(draft, 'deleted-provider')

    expect(result.providerName).toBe('deleted-provider')
  })

  /** 新建模式优先选择首选 model，再回退到 model[0]。 */
  it('picks preferred model id then first available model', () => {
    const draft: AgentDraft = { ...emptyAgentDraft(), defaultModelId: 'gone', variant: '' }
    const models = [
      model({ providerName: 'minimax', name: 'MiniMax-M2.7', config: modelConfig({ defaultVariant: 'default', variants: [v('default')] }) }),
      model({ providerName: 'anthropic', name: 'Claude-Sonnet-4.5', config: modelConfig({ defaultVariant: 'creative', variants: [v('creative')] }) }),
    ]

    const preferred = normalizeCreateAgentDraftSelection(draft, models, 'Claude-Sonnet-4.5')
    expect(preferred.defaultModelId).toBe('00000000-0000-4000-8000-000000000002')
    expect(preferred.variant).toBe('')

    const fallback = normalizeCreateAgentDraftSelection(draft, models)
    expect(fallback.defaultModelId).toBe('00000000-0000-4000-8000-000000000001')
    expect(fallback.variant).toBe('')

    const empty = normalizeCreateAgentDraftSelection(draft, [])
    expect(empty.defaultModelId).toBe('')
  })

  it('keeps the current Agent model and variant when the model is off-page', () => {
    const draft: AgentDraft = {
      ...emptyAgentDraft(),
      defaultModelId: 'old-model',
      variant: 'persisted-override',
    }
    const unrelatedModel = model({
      providerName: 'unrelated',
      name: 'different-model',
      config: modelConfig({
        variants: [v('unrelated-variant')],
        defaultVariant: 'unrelated-variant',
      }),
    })

    const result = normalizeAgentDraftDefaultVariant(draft, [unrelatedModel])

    expect(result.defaultModelId).toBe('old-model')
    expect(result.variant).toBe('persisted-override')
  })

  it('clears an invalid variant override when the selected model is loaded', () => {
    const draft: AgentDraft = {
      ...emptyAgentDraft(),
      defaultModelId: '00000000-0000-4000-8000-000000000004',
      variant: 'unrelated-variant',
    }
    const originalModel = model({
      providerName: 'original',
      name: 'original-model',
      config: modelConfig({
        variants: [v('original-variant')],
        defaultVariant: 'original-variant',
      }),
    })
    const unrelatedModel = model({
      providerName: 'unrelated',
      name: 'different-model',
      config: modelConfig({
        variants: [v('unrelated-variant')],
        defaultVariant: 'unrelated-variant',
      }),
    })

    const result = normalizeAgentDraftDefaultVariant(draft, [unrelatedModel, originalModel])

    expect(result.defaultModelId).toBe('00000000-0000-4000-8000-000000000004')
    expect(result.variant).toBe('unrelated-variant')
  })
})
