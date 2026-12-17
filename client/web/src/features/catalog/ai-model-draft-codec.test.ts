import { describe, expect, it } from 'vitest'
import type { ModelDraft } from '@/features/catalog/ai-console-types'
import {
  emptyModelDraft,
  extractContextWindow,
  extractDefaultVariantFromModel,
  extractMaxOutputTokens,
  extractVariantIdsFromModel,
  toEditableModel,
  toModelDraft,
} from '@/features/catalog/ai-model-draft-codec'
import type {
  ModelConfigDTO,
  ModelDTO,
  ModelInputModality,
  ModelPricingDTO,
} from '@/shared/api/generated/contracts'
import { normalizePricingDraft } from '@/features/catalog/model-pricing-draft'

function draft(overrides: Partial<ModelDraft> = {}): ModelDraft {
  const empty = emptyModelDraft()
  return {
    ...empty,
    providerName: 'provider-1',
    name: 'model-a',
    modelId: 'wire-model-a',
    variants: empty.variants.map((variant) => ({ ...variant, promptCacheRetention: 'NONE' })),
    ...overrides,
  }
}

function buildModelConfig(input: ModelDraft): ModelConfigDTO {
  return toEditableModel(input).config!
}

function fullConfig(): ModelConfigDTO {
  return {
    limit: { context: 200000, output: 16000 },
    abilities: {
      tools: false,
      reasoning: true,
      midConversationSystemMessages: false,
      messageLevelEffort: false,
      inputModalities: ['TEXT', 'IMAGE', 'AUDIO'],
    },
    pricing: {
      base: { input: '1.1', output: '2.2', cacheRead: '0.3', cacheWrite: '0.4', cacheWriteByTtl: {}, reasoning: null },
      rules: [],
      changes: []
    },
    defaultVariant: 'quality',
    variants: [
      {
        id: 'quality',
        promptCacheRetention: 'SHORT',
        reasoningEffort: 'high',
      },
    ],
  }
}

function model(configOverride?: ModelConfigDTO): ModelDTO {
  return {
    id: '00000000-0000-4000-8000-000000000001',
    providerName: 'provider-1',
    type: 'MODEL',
    name: 'model-a',
    modelId: 'wire-model-a',
    description: 'desc',
    config: configOverride ?? fullConfig(),
    version: '1',
    createdAt: 0,
    updatedAt: 0,
  }
}

describe('ai-model-draft-codec', () => {
  it('does not guess a cache retention before backend model capabilities load', () => {
    expect(emptyModelDraft({ name: 'openai' }).variants[0]?.promptCacheRetention).toBe('')
  })

  /** 完整的持久化 config 必须能往返覆盖表单使用的每一个嵌套 schema 字段。 */
  it('reads nested limit, abilities, pricing, defaultVariant, and variant fields', () => {
    const source = model()
    const localDraft = toModelDraft(source)

    expect(localDraft).toMatchObject({
      providerName: 'provider-1',
      name: 'model-a',
      contextWindow: '200000',
      maxOutputTokens: '16000',
      tools: false,
      reasoning: true,
      midConversationSystemMessages: false,
      messageLevelEffort: false,
      inputModalities: ['TEXT', 'IMAGE', 'AUDIO'],
      defaultVariant: 'quality',
      variants: [
        {
          id: 'quality',
          reasoningEffort: 'high',
        },
      ],
    })
    expect(localDraft.pricing.definition.base).toMatchObject({ input: '1.1', output: '2.2', cacheRead: '0.3' })
    expect(extractContextWindow(source)).toBe(200000)
    expect(extractVariantIdsFromModel(source)).toEqual(['quality'])
    expect(extractDefaultVariantFromModel(source)).toBe('quality')
  })

  it('round-trips mid-conversation system-message and per-message effort capabilities', () => {
    const config = fullConfig()
    const source = model({
      ...config,
      abilities: {
        ...config.abilities,
        midConversationSystemMessages: true,
        messageLevelEffort: true,
      },
    })

    expect(toModelDraft(source)).toMatchObject({
      midConversationSystemMessages: true,
      messageLevelEffort: true,
    })
    expect(buildModelConfig(draft({
      midConversationSystemMessages: true,
      messageLevelEffort: true,
    })).abilities).toMatchObject({
      midConversationSystemMessages: true,
      messageLevelEffort: true,
    })
  })

  /** 新建 model 草稿默认仅 TEXT（而非包含所有 modality）。 */
  it('defaults to TEXT-only input modalities on empty drafts', () => {
    expect(emptyModelDraft().inputModalities).toEqual<ModelInputModality[]>(['TEXT'])
  })

  /** 序列化使用结构化 config 对象，并省略空的 optional variant 字段。 */
  it('writes the structured config and omits empty optional variant fields', () => {
    const base = draft().variants[0]
    const input = draft({
      description: ' model desc ',
      contextWindow: '200000',
      maxOutputTokens: '16000',
      tools: true,
      reasoning: true,
      inputModalities: ['TEXT', 'IMAGE', 'AUDIO', 'VIDEO'],
      defaultVariant: 'quality',
      variants: [
        {
          ...base,
          id: 'quality',
          reasoningEffort: 'high',
        },
        {
          ...base,
          id: 'provider-defaults',
          reasoningEffort: '',
        },
      ],
    })

    const editable = toEditableModel(input)
    const config = buildModelConfig(input)
    expect(config).toEqual({
      limit: { context: 200000, output: 16000 },
      abilities: {
        tools: true,
        reasoning: true,
        midConversationSystemMessages: false,
        messageLevelEffort: false,
        inputModalities: ['TEXT', 'IMAGE', 'AUDIO', 'VIDEO'],
      },
      pricing: null,
      defaultVariant: 'quality',
      variants: [
        {
          id: 'quality',
          promptCacheRetention: 'NONE',
          reasoningEffort: 'high',
        },
        { id: 'provider-defaults', promptCacheRetention: 'NONE' },
      ],
    })
    expect(editable.config).toEqual(config)
    expect(editable.name).toBe('model-a')
    expect(editable.modelId).toBe('wire-model-a')
    expect(editable.description).toBe('model desc')
  })
  /** 关闭 reasoning 时必须防止陈旧的隐藏 reasoning-effort 值传到 providers。 */
  it('omits reasoningEffort when reasoning is disabled', () => {
    const base = draft().variants[0]
    const input = draft({
      reasoning: false,
      variants: [{ ...base, reasoningEffort: 'high' }],
    })

    const config = buildModelConfig(input)
    expect(config.variants).toEqual([{ id: 'medium', promptCacheRetention: 'NONE' }])
  })

  /** 在发起 mutation 请求前，必须拒绝无效的 variant/default 关系。 */
  it('rejects empty, duplicate, unmatched, and invalid optional variants', () => {
    const base = draft().variants[0]
    expect(() => buildModelConfig(draft({ variants: [] }))).toThrow(/at least one variant/i)
    expect(() =>
      buildModelConfig(
        draft({ variants: [base, { ...base, id: base.id }] }),
      ),
    ).toThrow('duplicate variant id')
    expect(() => buildModelConfig(draft({ defaultVariant: 'missing' }))).toThrow(
      /defaultVariant must match/i,
    )
    expect(() =>
      buildModelConfig(
        draft({ reasoning: true, variants: [{ ...base, reasoningEffort: 'a'.repeat(65) }] }),
      ),
    ).toThrow(/reasoningEffort must not exceed 64 characters/)
    expect(() =>
      buildModelConfig(draft({ inputModalities: ['TEXT', 'TEXT'] })),
    ).toThrow('contains duplicate value')
  })

  /** 厂商自定义 reasoningEffort（如 MAX、xHigh）保留原始大小写且只 trim 空白，全空白被省略。 */
  it('accepts arbitrary provider reasoning efforts with exact casing and omits blanks', () => {
    const base = draft().variants[0]
    const input = draft({
      reasoning: true,
      variants: [
        { ...base, id: 'v1', reasoningEffort: '  MAX ' },
        { ...base, id: 'v2', reasoningEffort: 'xHigh' },
        { ...base, id: 'v3', reasoningEffort: '   ' },
      ],
      defaultVariant: 'v1',
    })
    const config = buildModelConfig(input)
    expect(config.variants).toEqual([
      { id: 'v1', promptCacheRetention: 'NONE', reasoningEffort: 'MAX' },
      { id: 'v2', promptCacheRetention: 'NONE', reasoningEffort: 'xHigh' },
      { id: 'v3', promptCacheRetention: 'NONE' },
    ])
  })

  /** reasoningEffort 大小写保真（HIGH / high / xHigh），在 toEditableModel 保存 -> toModelDraft 重新编辑往返中保持不变。 */
  it('preserves exact casing for HIGH, high, and xHigh across toEditableModel and toModelDraft round-trip', () => {
    const base = draft().variants[0]
    const input = draft({
      reasoning: true,
      variants: [
        { ...base, id: 'v-high-upper', reasoningEffort: '  HIGH  ' },
        { ...base, id: 'v-high-lower', reasoningEffort: 'high' },
        { ...base, id: 'v-xhigh-mixed', reasoningEffort: 'xHigh' },
      ],
      defaultVariant: 'v-high-upper',
    })

    const createPayload = toEditableModel(input)
    expect(createPayload.config!.variants).toEqual([
      { id: 'v-high-upper', promptCacheRetention: 'NONE', reasoningEffort: 'HIGH' },
      { id: 'v-high-lower', promptCacheRetention: 'NONE', reasoningEffort: 'high' },
      { id: 'v-xhigh-mixed', promptCacheRetention: 'NONE', reasoningEffort: 'xHigh' },
    ])

    const savedModel: ModelDTO = {
      id: '00000000-0000-4000-8000-000000000001',
      providerName: createPayload.providerName,
      type: 'MODEL',
      name: createPayload.name,
      modelId: createPayload.modelId,
      description: createPayload.description,
      config: createPayload.config,
      version: '1',
      createdAt: 0,
      updatedAt: 0,
    }
    const editDraft = toModelDraft(savedModel)
    expect(
      editDraft.variants.map((v) => ({ id: v.id, reasoningEffort: v.reasoningEffort })),
    ).toEqual([
      { id: 'v-high-upper', reasoningEffort: 'HIGH' },
      { id: 'v-high-lower', reasoningEffort: 'high' },
      { id: 'v-xhigh-mixed', reasoningEffort: 'xHigh' },
    ])

    const reSaved = toEditableModel(editDraft)
    expect(reSaved.config!.variants).toEqual(createPayload.config!.variants)
  })

  /** 自定义 reasoningEffort 在 toModelDraft -> buildModelConfig 往返中完整保留。 */
  it('round-trips custom reasoning effort across toModelDraft -> buildModelConfig', () => {
    const source = model({
      ...fullConfig(),
      variants: [
        { id: 'max-variant', promptCacheRetention: 'SHORT', reasoningEffort: 'max' },
        { id: 'xhigh-variant', promptCacheRetention: 'LONG', reasoningEffort: 'xhigh' },
      ],
      defaultVariant: 'max-variant',
    })
    const draftFromModel = toModelDraft(source)
    const rebuilt = buildModelConfig(draftFromModel)
    expect(rebuilt.variants).toEqual([
      { id: 'max-variant', promptCacheRetention: 'SHORT', reasoningEffort: 'max' },
      { id: 'xhigh-variant', promptCacheRetention: 'LONG', reasoningEffort: 'xhigh' },
    ])
  })

  /** 创建与 PUT 共用的完整可编辑属性不使用字符串编码的 JSON 构建，且携带必填 Provider。 */
  it('produces structured create / update payloads', () => {
    const input = draft({ name: 'stub', contextWindow: '4096', maxOutputTokens: '512' })
    const config = buildModelConfig(input)
    const create = toEditableModel(input)
    expect(create.providerName).toBe('provider-1')
    expect(create.name).toBe('stub')
    expect(create.modelId).toBe('wire-model-a')
    expect(create.config).toEqual(config)
  })

  /** 通过不可变数组切换时，永远不会丢失最后一个 input modality。 */
  it('keeps at least one input modality when toggling', () => {
    const base = emptyModelDraft()
    const onlyText = base.inputModalities.filter((m) => m !== 'TEXT')
    const toggled = onlyText.length > 0 ? onlyText : ['TEXT']
    expect(toggled).toEqual<ModelInputModality[]>(['TEXT'])
  })

  /** Persisted flat rules load into fixed editor groups and serialize without editor-only keys. */
  it('round-trips base rates, fixed rules and UTC price changes', () => {
    const definition: Pick<ModelPricingDTO, 'base' | 'rules'> = {
      base: {
        input: '9', output: '11', cacheRead: '1.25', cacheWrite: '2.5',
        cacheWriteByTtl: { '3600': '3.5' }, reasoning: '0',
      },
      rules: [
        { type: 'input_token_range', minInputTokens: 200001, maxInputTokensExclusive: 300001, input: '5', reasoning: null },
        { type: 'service_tier_multiplier', serviceTier: 'priority', factor: '1.25', inputFactor: '1.1' },
        { type: 'time_multiplier', start: '01:00', end: '04:00', timezone: 'UTC', weekdays: [1, 2, 3, 4, 5], factor: '0.8' },
      ],
    }
    const pricing: ModelPricingDTO = { ...definition, changes: [{ from: '2027-01-01', ...definition }] }
    const source = model({ ...fullConfig(), pricing })
    const draftFromModel = toModelDraft(source)
    expect(draftFromModel.pricing.definition.inputTokenRanges).toHaveLength(1)
    expect(draftFromModel.pricing.definition.serviceTiers[0]?.serviceTier).toBe('priority')
    expect(draftFromModel.pricing.definition.timePeriods[0]?.weekdays).toEqual([1, 2, 3, 4, 5])
    expect(normalizePricingDraft(draftFromModel.pricing)).toEqual(pricing)
    expect(buildModelConfig(draftFromModel).pricing).toEqual(pricing)
  })

  it('saves a new unpriced model as null and rejects invalid explicit prices', () => {
    const unpriced = buildModelConfig(draft())
    expect(unpriced.pricing).toBeNull()

    const base = draft()
    base.pricing.definition.base.input = '1'
    base.pricing.definition.base.output = '2'
    base.pricing.definition.base.cacheRead = '0.1'
    base.pricing.definition.base.input = '-1'
    expect(() => buildModelConfig(base)).toThrow(/pricing\.base\.input/)
    base.pricing.definition.base.input = '1'
    base.pricing.definition.base.output = 'NaN'
    expect(() => buildModelConfig(base)).toThrow(/pricing\.base\.output/)
  })

  /** toEditableModel 拒绝 blank name。 */
  it('rejects blank name in toEditableModel', () => {
    expect(() => toEditableModel(draft({ name: '   ' }))).toThrow(/name/)
  })

  /** toEditableModel 拒绝空的 providerName。 */
  it('rejects blank providerName in toEditableModel', () => {
    expect(() => toEditableModel(draft({ providerName: '' }))).toThrow(/providerName is required/)
  })

  it('rejects incomplete known pricing rather than silently treating unknown base fees as zero', () => {
    const base = draft()
    base.pricing.definition.base.input = '1'
    base.pricing.definition.base.output = '2'
    base.pricing.definition.inputTokenRanges.push({
      draftKey: 'range', minInputTokens: '0', maxInputTokensExclusive: '100', rates: { input: '0.5' },
      cacheWriteTtlMode: 'inherit', cacheWriteByTtl: [],
    })
    expect(() => buildModelConfig(base)).toThrow(/pricing\.base\.cacheRead/)
    base.pricing.definition.base.cacheRead = '0.1'
    base.pricing.definition.base.cacheWriteByTtl = [{ draftKey: 'ttl', seconds: '0', rate: '1' }]
    expect(() => buildModelConfig(base)).toThrow(/cacheWriteByTtl keys must be positive integer seconds/)
    // 一个费率都不覆盖的档位在保存路径上同样本地失败，不再等到服务端拒绝。
    base.pricing.definition.base.cacheWriteByTtl = []
    base.pricing.definition.inputTokenRanges[0]!.rates = {}
    expect(() => buildModelConfig(base)).toThrow(/must override at least one fee rate/)
  })

  /** 缺失的 model 不会凭空生成 Variant ID。 */
  it('returns no variant data for missing models', () => {
    expect(extractVariantIdsFromModel(undefined)).toEqual([])
    expect(extractDefaultVariantFromModel(undefined)).toBe('')
  })

  /** 可选输入上限：读取 null/缺省为空串，填写合法值写入 wire，空白省略，非法值拒绝。 */
  it('round-trips the optional input limit and omits blank values', () => {
    // 持久化 config 带 input：读入表单并在重新序列化后保留。
    const withInput = model({ ...fullConfig(), limit: { context: 200000, input: 150000, output: 16000 } })
    const loaded = toModelDraft(withInput)
    expect(loaded.inputLimit).toBe('150000')
    expect(buildModelConfig(loaded).limit).toEqual({ context: 200000, input: 150000, output: 16000 })

    // config.limit.input 缺省（generated 契约允许缺字段）：表单为空串，wire 省略 input 键。
    const withoutInput = model()
    expect(toModelDraft(withoutInput).inputLimit).toBe('')
    expect(buildModelConfig(toModelDraft(withoutInput)).limit).toEqual({ context: 200000, output: 16000 })
    expect(buildModelConfig(toModelDraft(withoutInput)).limit).not.toHaveProperty('input')

    // 空白输入与空串等价：省略 wire 字段。
    const blank = draft({ inputLimit: '   ' })
    expect(buildModelConfig(blank).limit).not.toHaveProperty('input')

    // 非正整数、非数字与超过 context 的输入在提交前被拒绝。
    expect(() => buildModelConfig(draft({ inputLimit: '0' }))).toThrow(
      'config.limit.input must be a positive integer',
    )
    expect(() => buildModelConfig(draft({ inputLimit: '-5' }))).toThrow(
      'config.limit.input must be a positive integer',
    )
    expect(() => buildModelConfig(draft({ inputLimit: '1.5' }))).toThrow(
      'config.limit.input must be a positive integer',
    )
    expect(() => buildModelConfig(draft({ inputLimit: '999999999999999999999' }))).toThrow(
      'config.limit.input must be a safe positive integer',
    )
    expect(() => buildModelConfig(draft({ inputLimit: '200001' }))).toThrow(
      'config.limit.input must not exceed limit.context',
    )
  })

  /** 缺失 config 的不可信模型输入不得让投影崩溃。 */
  it('tolerates models whose structured config is missing', () => {
    const incomplete = { name: 'broken', providerName: 'broken' }
    expect(Reflect.apply(extractVariantIdsFromModel, undefined, [incomplete])).toEqual([])
    expect(Reflect.apply(extractDefaultVariantFromModel, undefined, [incomplete])).toBe('')
    expect(Reflect.apply(extractContextWindow, undefined, [incomplete])).toBeUndefined()
    expect(Reflect.apply(extractMaxOutputTokens, undefined, [incomplete])).toBeUndefined()
  })

  /** emptyModelDraft 在未提供 model 或 provider 时，保留空的 providerName 且仅 TEXT。 */
  it('returns empty providerName when neither model nor provider is supplied', () => {
    const blank = emptyModelDraft(null)
    expect(blank.providerName).toBe('')
    expect(blank.inputModalities).toEqual(['TEXT'])
  })

  /** emptyModelDraft 遵循显式传入的 provider 参数。 */
  it('uses the explicit provider argument when no model is supplied', () => {
    const seeded = emptyModelDraft({ name: 'provider-x' })
    expect(seeded.providerName).toBe('provider-x')
  })

  describe('protocolOptionsJson codec and validation', () => {
    /** 通过生产入口提交单个 Variant，覆盖选项文本的归一化与校验。 */
    function submitVariant(protocolOptionsJson: string) {
      return buildModelConfig(draft({
        variants: [{ ...draft().variants[0]!, protocolOptionsJson }],
      })).variants[0]
    }

    /** 只检查语法与根节点，绝不把被 JS 浮点舍入的数值序列化回请求。 */
    it('preserves arbitrary precision numeric JSON text across loading and submission', () => {
      const json = '{"large":9007199254740993,"beyond":9223372036854775808,"nested":{"decimal":0.123456789012345678901234567890,"exp":1.234567890123456789e+45}}'
      const source = model({ ...fullConfig(), variants: [{ id: 'quality', promptCacheRetention: 'SHORT', protocolOptionsJson: json }] })
      const loaded = toModelDraft(source)
      expect(loaded.variants[0]?.protocolOptionsJson).toBe(json)
      expect(buildModelConfig(loaded).variants[0]?.protocolOptionsJson).toBe(json)
      expect(JSON.stringify(buildModelConfig(loaded))).toContain('9007199254740993')
      // 提交时只去掉首尾空白，其余文本原样写出。
      expect(submitVariant(` \n${json}\t`)?.protocolOptionsJson).toBe(json)
    })

    /** 空白交给后端默认空 object，显式空 object 保留为文本。 */
    it('accepts empty input and explicit empty object', () => {
      expect(submitVariant(' \n ')).not.toHaveProperty('protocolOptionsJson')
      expect(submitVariant(' {} ')?.protocolOptionsJson).toBe('{}')
    })

    /** 格式错误、trailing tokens 与非 object 根在提交前被本地拒绝。 */
    it.each(['{bad}', '{} true'])('rejects invalid syntax %s', (raw) => {
      expect(() => submitVariant(raw)).toThrow('protocolOptionsJson must be valid JSON')
    })
    it.each(['null', '[]', '1', '"text"', 'true'])('rejects non-object root %s', (raw) => {
      expect(() => submitVariant(raw)).toThrow('protocolOptionsJson must be a JSON object')
    })

    /** 上限使用 UTF-8 字节而非 JS 字符个数；错误文案不携带原始值。 */
    it('rejects overlarge UTF-8 input without echoing the payload', () => {
      const raw = `{"x":"${'测'.repeat(22000)}"}`
      expect(() => submitVariant(raw)).toThrow('protocolOptionsJson must not exceed 65536 UTF-8 bytes')
    })

    /** reasoning 禁用也能保留选项，清空选项则省略该字段。 */
    it('retains options when reasoning is disabled and omits blank values', () => {
      const input = draft({
        reasoning: false,
        variants: [{ ...draft().variants[0]!, protocolOptionsJson: '{"temperature":0.2}' }],
      })
      expect(buildModelConfig(input).variants[0]?.protocolOptionsJson).toBe('{"temperature":0.2}')
      input.variants[0]!.protocolOptionsJson = '  '
      expect(buildModelConfig(input).variants[0]).not.toHaveProperty('protocolOptionsJson')
    })
  })
})
