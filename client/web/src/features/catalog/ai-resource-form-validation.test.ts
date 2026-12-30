import { describe, expect, it } from 'vitest'
import type { AgentDTO } from '@/shared/api/generated/contracts'
import { ApiError } from '@/shared/api/client'
import { toUserFacingErrorMessage } from '@/shared/lib/user-facing-error'
import { createElement } from 'react'
import { render } from '@testing-library/react'
import { ModelGroupMembersSection } from '@/features/catalog/ModelGroupMembersSection'
import { emptyModelGroupDraft, toEditableModelGroup } from '@/features/catalog/ai-model-group-draft-codec'
import { emptyModelDraft } from '@/features/catalog/ai-model-draft-codec'
import { newVariantDraft } from '@/features/catalog/ai-resource-draft-primitives'
import type {
  AgentDraft,
  ModelDraft,
  ModelGroupDraft,
  ProviderDraft,
  ResourceModal,
} from '@/features/catalog/ai-console-types'
import {
  validateResourceDraft,
} from '@/features/catalog/ai-resource-form-validation'
import { setLocale } from '@/shared/i18n'

const EMPTY_AGENT_DRAFT: AgentDraft = {
  name: '', description: '', driver: 'builtin', systemPrompt: '',
  defaultModelId: '1', variant: '',
  tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [], environmentId: '', runtime: '', model: '', effort: '',
  nativeAgent: '', launchArgs: [],
}

function draft(overrides: Partial<ModelDraft> = {}): ModelDraft {
  const empty = emptyModelDraft()
  return {
    ...empty,
    variants: empty.variants.map((variant) => ({ ...variant, promptCacheRetention: 'NONE' })),
    providerName: 'provider-1',
    name: 'model',
    modelId: 'wire-model',
    ...overrides,
  }
}

function providerDraft(): ProviderDraft {
  return {
    name: 'p',
    description: '',
    providerType: 'openai',
    baseUrl: '',
    credential: '',
    credentialConfigured: false,
    clearCredential: false,
    modelCallTimeoutMillis: '',
    modelCallIdleTimeoutMillis: '',
    modelHttpRetryStatusCodes: null,
  }
}

function provider(overrides: Partial<ProviderDraft> = {}): ProviderDraft {
  return {
    name: 'provider',
    description: '',
    providerType: 'openai',
    baseUrl: '',
    credential: '',
    credentialConfigured: false,
    clearCredential: false,
    modelCallTimeoutMillis: '1800000',
    modelCallIdleTimeoutMillis: '120000',
    modelHttpRetryStatusCodes: null,
    ...overrides,
  }
}

function validVariant(overrides: Parameters<typeof newVariantDraft>[0] = {}) {
  return newVariantDraft({ promptCacheRetention: 'NONE', ...overrides })
}

function model(overrides: Partial<ModelDraft> = {}): ModelDraft {
  const empty = emptyModelDraft({ name: 'minimax' })
  return {
    ...empty,
    name: 'model',
    modelId: 'wire-model',
    variants: empty.variants.map((variant) => ({ ...variant, promptCacheRetention: 'NONE' })),
    ...overrides,
  }
}

function agent(overrides: Partial<AgentDraft> = {}): AgentDraft {
  return {
    ...EMPTY_AGENT_DRAFT,
    name: 'agent',
    variant: 'medium',
    ...overrides,
  }
}

function validate(
  modal: ResourceModal,
  overrides: {
    providerDraft?: ProviderDraft
    modelDraft?: ModelDraft
    modelGroupDraft?: ModelGroupDraft
    agentDraft?: AgentDraft
  } = {},
) {
  return validateResourceDraft(modal, {
    providerDraft: overrides.providerDraft ?? provider(),
    modelDraft: overrides.modelDraft ?? model(),
    modelGroupDraft: overrides.modelGroupDraft ?? emptyModelGroupDraft(),
    agentDraft: overrides.agentDraft ?? agent(),
  })
}

describe('ai-resource-form-validation', () => {
  it('rejects a model draft with a blank provider', () => {
    const result = validateResourceDraft(
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      {
        providerDraft: { ...providerDraft(), name: '' },
        modelDraft: draft({ providerName: '   ' }),
        modelGroupDraft: emptyModelGroupDraft(),
        agentDraft: { ...EMPTY_AGENT_DRAFT },
      },
    )
    expect(result.ok).toBe(false)
    expect(result.fields.providerName).toBeDefined()
  })

  it('rejects a model draft with a blank name', () => {
    const result = validateResourceDraft(
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      {
        providerDraft: providerDraft(),
        modelDraft: draft({ name: '   ' }),
        modelGroupDraft: emptyModelGroupDraft(),
        agentDraft: { ...EMPTY_AGENT_DRAFT },
      },
    )
    expect(result.ok).toBe(false)
    expect(result.fields.name).toBeDefined()
  })

  it('rejects empty input modalities', () => {
    const result = validateResourceDraft(
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      {
        providerDraft: providerDraft(),
        modelDraft: draft({ inputModalities: [] }),
        modelGroupDraft: emptyModelGroupDraft(),
        agentDraft: { ...EMPTY_AGENT_DRAFT },
      },
    )
    expect(result.ok).toBe(false)
    expect(result.fields.inputModalities).toBeDefined()
  })

  it('rejects a defaultVariant that does not exist', () => {
    const result = validateResourceDraft(
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      {
        providerDraft: providerDraft(),
        modelDraft: draft({
          defaultVariant: 'stale',
          variants: [
            validVariant({
              id: 'fast',
              reasoningEffort: '',
              protocolOptionsJson: '',
            }),
            validVariant({
              id: 'creative',
              reasoningEffort: '',
              protocolOptionsJson: '',
            }),
          ],
        }),
        modelGroupDraft: emptyModelGroupDraft(),
        agentDraft: { ...EMPTY_AGENT_DRAFT },
      },
    )
    expect(result.ok).toBe(false)
    expect(result.fields.defaultVariant).toBeDefined()
  })

  /** Reasoning 开启时全部 variant 的空思考强度仍然合法：空值表示不覆盖协议默认。 */
  it('accepts empty reasoning effort as the protocol default when reasoning is enabled', () => {
    const result = validateResourceDraft(
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      {
        providerDraft: providerDraft(),
        modelDraft: draft({
          reasoning: true,
          variants: [
            validVariant({
              id: 'medium',
              reasoningEffort: '',
              protocolOptionsJson: '',
            }),
          ],
        }),
        modelGroupDraft: emptyModelGroupDraft(),
        agentDraft: { ...EMPTY_AGENT_DRAFT },
      },
    )
    expect(result.ok).toBe(true)
    expect(result.fields).toEqual({})
  })

  /** 校验不得写回或补全 reasoningEffort：draft 必须保持用户输入的原样。 */
  it('does not mutate the model draft while validating', () => {
    const modelDraft = draft({
      reasoning: true,
      variants: [validVariant({ id: 'medium', reasoningEffort: '', protocolOptionsJson: '' })],
    })
    const snapshot = JSON.stringify(modelDraft)
    const result = validateResourceDraft(
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      {
        providerDraft: providerDraft(),
        modelDraft,
        modelGroupDraft: emptyModelGroupDraft(),
        agentDraft: { ...EMPTY_AGENT_DRAFT },
      },
    )
    expect(result.ok).toBe(true)
    expect(JSON.stringify(modelDraft)).toBe(snapshot)
  })



  describe('protocolOptions form validation', () => {
    it('accepts valid protocolOptions JSON object on create', () => {
      const result = validateResourceDraft(
        { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
        {
          providerDraft: providerDraft(),
          modelDraft: draft({
            variants: [
              validVariant({
                id: 'medium',
                reasoningEffort: '',
                protocolOptionsJson: '{\n  "temperature": 0.7\n}',
              }),
            ],
          }),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(result.ok).toBe(true)
      expect(result.fields).toEqual({})
    })

    it('rejects invalid protocolOptions JSON and surfaces localized variant-specific error', () => {
      setLocale('zh-CN')
      const result = validateResourceDraft(
        { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
        {
          providerDraft: providerDraft(),
          modelDraft: draft({
            defaultVariant: 'fast',
            variants: [
              validVariant({
                id: 'fast',
                reasoningEffort: '',
                protocolOptionsJson: '{ not valid json }',
              }),
            ],
          }),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(result.ok).toBe(false)
      expect(result.message).toBe('预设「fast」的原生协议选项必须是有效的 JSON')
      expect(result.fields.variants).toBe(result.message)
    })

    it('rejects non-object root (array/scalar/null) with localized variant-specific error', () => {
      setLocale('zh-CN')
      const result = validateResourceDraft(
        { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
        {
          providerDraft: providerDraft(),
          modelDraft: draft({
            defaultVariant: 'fast',
            variants: [
              validVariant({
                id: 'fast',
                reasoningEffort: '',
                protocolOptionsJson: '[1, 2, 3]',
              }),
            ],
          }),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(result.ok).toBe(false)
      expect(result.message).toBe('预设「fast」的原生协议选项必须是 JSON 对象')
      expect(result.fields.variants).toBe(result.message)
    })

    it('validates protocolOptions even when model reasoning is disabled', () => {
      setLocale('zh-CN')
      const result = validateResourceDraft(
        { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
        {
          providerDraft: providerDraft(),
          modelDraft: draft({
            reasoning: false,
            defaultVariant: 'standard',
            variants: [
              validVariant({
                id: 'standard',
                reasoningEffort: '',
                protocolOptionsJson: 'null',
              }),
            ],
          }),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(result.ok).toBe(false)
      expect(result.message).toBe('预设「standard」的原生协议选项必须是 JSON 对象')
      expect(result.fields.variants).toBe(result.message)
    })

    it('supports English locale for protocolOptions validation error messages', () => {
      setLocale('en-US')
      try {
        const syntax = validate(
          { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
          { modelDraft: model({ defaultVariant: 'fast', variants: [validVariant({ id: 'fast', protocolOptionsJson: '{bad' })] }) },
        )
        expect(syntax.fields.variants).toBe('Variant "fast" protocolOptions must be valid JSON')
        const root = validate(
          { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
          { modelDraft: model({ defaultVariant: 'fast', variants: [validVariant({ id: 'fast', protocolOptionsJson: '[1]' })] }) },
        )
        expect(root.fields.variants).toBe('Variant "fast" protocolOptions must be a JSON object')
      } finally {
        setLocale('zh-CN')
      }
    })
  })

  describe('provider baseUrl validation', () => {
    it.each([
      'api.openai.com/v1',
      'not a url',
      'https://user:pw@host/v1',
      'https://api.openai.com:0/v1',
      'https://api.openai.com:65536/v1',
      'https://api.openai.com:/v1',
      'https://api\\openai.com/v1',
    ])(
      'rejects invalid provider baseUrl %s on create and edit in fields.baseUrl',
      (invalidUrl) => {
        setLocale('zh-CN')
        const expected = '请输入 http 或 https 地址，不要包含用户名、密码、查询参数或片段'
        for (const modal of [
          { kind: 'provider', mode: 'create' },
          { kind: 'provider', mode: 'edit', name: 'provider', expectedVersion: '1' },
        ] as ResourceModal[]) {
          const result = validate(modal, { providerDraft: provider({ baseUrl: invalidUrl }) })
          expect(result).toEqual({
            ok: false,
            message: expected,
            fields: { baseUrl: expected },
          })
        }
      },
    )

    it('localizes provider baseUrl validation error in English and rejects query, fragment, and bad schemes', () => {
      setLocale('en-US')
      try {
        const expected = 'Enter an http or https URL without a username, password, query, or fragment'
        for (const invalidUrl of [
          'ftp://api.openai.com/v1',
          'https://@host/v1',
          'https://api.openai.com/v1?x=1',
          'https://api.openai.com/v1?',
          'https://api.openai.com/v1#frag',
          'https://api.openai.com/v1#',
          'http:///v1',
          'http:api.openai.com/v1',
        ]) {
          expect(
            validate(
              { kind: 'provider', mode: 'create' },
              { providerDraft: provider({ baseUrl: invalidUrl }) },
            ),
          ).toEqual({ ok: false, message: expected, fields: { baseUrl: expected } })
        }
      } finally {
        setLocale('zh-CN')
      }
    })

    it('accepts blank and valid http/https provider baseUrls', () => {
      for (const validUrl of [
        '',
        '   ',
        'https://api.openai.com/v1',
        'http://[::1]:8080/v1/',
        'https://api.openai.com:8443/base%20path/v1',
        'https://api.openai.com:1/v1',
        'https://api.openai.com:65535/v1',
      ]) {
        expect(
          validate(
            { kind: 'provider', mode: 'create' },
            { providerDraft: provider({ baseUrl: validUrl }) },
          ),
        ).toEqual({ ok: true, message: '', fields: {} })
      }
    })
  })

  describe('provider timeout validation', () => {
    // 超时是本地可控输入：非法值必须是可读的整数提示，不能被显示成网络故障。
    it('reports the integer requirement instead of a network failure', () => {
      setLocale('zh-CN')
      const invalid = validateResourceDraft(
        { kind: 'provider', mode: 'create' },
        {
          providerDraft: {
            ...providerDraft(),
            name: 'timeout-provider',
            modelCallTimeoutMillis: '1,800,000',
          },
          modelDraft: draft(),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(invalid.ok).toBe(false)
      expect(invalid.message).toBe('模型调用超时必须是正整数毫秒')
      expect(invalid.fields.general).toBe(invalid.message)

      setLocale('en-US')
      const invalidEnglish = validateResourceDraft(
        { kind: 'provider', mode: 'create' },
        {
          providerDraft: {
            ...providerDraft(),
            name: 'timeout-provider',
            modelCallIdleTimeoutMillis: '1.5',
          },
          modelDraft: draft(),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(invalidEnglish.ok).toBe(false)
      expect(invalidEnglish.message).toBe('Model call timeouts must be positive whole milliseconds')
      setLocale('zh-CN')
    })
  })

  describe('provider http retry policy validation', () => {
    it('accepts inherit (null), disabled ([]), and valid custom status codes', () => {
      // Inherit
      const inheritResult = validateResourceDraft(
        { kind: 'provider', mode: 'create' },
        {
          providerDraft: { ...providerDraft(), name: 'valid-provider', modelHttpRetryStatusCodes: null },
          modelDraft: draft(),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(inheritResult.ok).toBe(true)

      // Disabled ([])
      const disabledResult = validateResourceDraft(
        { kind: 'provider', mode: 'create' },
        {
          providerDraft: { ...providerDraft(), name: 'valid-provider', modelHttpRetryStatusCodes: [] },
          modelDraft: draft(),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(disabledResult.ok).toBe(true)

      // Custom valid list
      const customResult = validateResourceDraft(
        { kind: 'provider', mode: 'create' },
        {
          providerDraft: {
            ...providerDraft(),
            name: 'valid-provider',
            modelHttpRetryStatusCodes: [408, 429, 500, 502, 503, 504],
          },
          modelDraft: draft(),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(customResult.ok).toBe(true)
    })

    it('blocks save when invalid status codes are staged in provider draft', () => {
      // Out of range (< 400 or > 599)
      const outOfRangeResult = validateResourceDraft(
        { kind: 'provider', mode: 'create' },
        {
          providerDraft: { ...providerDraft(), name: 'valid-provider', modelHttpRetryStatusCodes: [200] },
          modelDraft: draft(),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(outOfRangeResult.ok).toBe(false)

      // Non-integer string
      const nonIntResult = validateResourceDraft(
        { kind: 'provider', mode: 'create' },
        {
          providerDraft: { ...providerDraft(), name: 'valid-provider', modelHttpRetryStatusCodes: [429, 'xyz'] },
          modelDraft: draft(),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(nonIntResult.ok).toBe(false)

      // Duplicate
      const dupResult = validateResourceDraft(
        { kind: 'provider', mode: 'create' },
        {
          providerDraft: { ...providerDraft(), name: 'valid-provider', modelHttpRetryStatusCodes: [429, 429] },
          modelDraft: draft(),
          modelGroupDraft: emptyModelGroupDraft(),
          agentDraft: { ...EMPTY_AGENT_DRAFT },
        },
      )
      expect(dupResult.ok).toBe(false)
    })
  })

  describe('additional branches', () => {
    // 测试意图：HTTP 失败只按结构化 status/code 分类，标题文本不参与判断。
    it.each([
      [new ApiError('Request failed', undefined, 'network_error'), /网络异常/],
      [new ApiError('Request timeout', undefined, 'timeout'), /网络异常/],
      [new ApiError('Unauthorized', 401), /没有权限/],
      [new ApiError('Forbidden', 403), /没有权限/],
      [new ApiError('Not Found', 404), /不存在/],
      [new ApiError('Conflict', 409), /冲突/],
      [new ApiError('Internal Server Error', 500), /服务暂时异常/],
      // 标题伪装成别的分类也不影响判断：状态码才是事实。
      [new ApiError('Conflict', 500), /服务暂时异常/],
    ])('classifies api error %# by status/code', (error, expected) => {
      expect(toUserFacingErrorMessage(error, 'ai.catalog.validation.saveForm')).toMatch(expected)
    })

    // 测试意图：没有 status 的普通 Error 或字符串一律走调用方指定的兜底，不按文本冒充 HTTP 分类。
    it('falls back to saveForm for non-ApiError values and plain status-like text', () => {
      for (const value of [new Error('401 Unauthorized'), new Error('409 Conflict'), undefined, 'opaque failure']) {
        expect(toUserFacingErrorMessage(value, 'ai.catalog.validation.saveForm')).toBe('保存失败，请检查表单后重试')
      }
    })

    it.each([
      { kind: 'provider', mode: 'create' },
      { kind: 'provider', mode: 'edit', name: 'provider' },
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      { kind: 'model', mode: 'edit', resourceKind: 'MODEL', name: 'model' },
      { kind: 'agent', mode: 'create' },
      { kind: 'agent', mode: 'edit', name: 'agent' },
    ] as ResourceModal[])('accepts a complete $kind $mode body', (modal) => {
      expect(validate(modal)).toEqual({ ok: true, message: '', fields: {} })
    })

    /** 空思考强度表示协议默认，不被自动补全；显式 effort 原样保留。 */
    it('keeps blank reasoning effort as the protocol default and preserves explicit effort', () => {
      const withBlankEffort = model({ reasoning: true })
      const blankResult = validate(
        { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
        { modelDraft: withBlankEffort },
      )
      expect(blankResult.ok).toBe(true)
      expect(withBlankEffort.variants[0]!.reasoningEffort).toBe('')

      const withExplicitEffort = model({
        reasoning: true,
        variants: [{ ...model().variants[0]!, reasoningEffort: 'high' }],
      })
      expect(
        validate(
          { kind: 'model', mode: 'edit', resourceKind: 'MODEL', name: 'model', expectedVersion: '1' },
          { modelDraft: withExplicitEffort },
        ).ok,
      ).toBe(true)
    })

    it('rejects one blank variant among valid ones on variants only', () => {
      const result = validate(
        { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
        {
          modelDraft: model({
            defaultVariant: 'valid',
            variants: [
              { ...model().variants[0]!, id: '' },
              { ...model().variants[0]!, id: 'valid' },
            ],
          }),
        },
      )
      expect(result.ok).toBe(false)
      expect(result.fields).toEqual({ variants: '请至少添加一个模型预设，并填写预设 ID' })
    })

    it('rejects invalid base rates without defaulting an unpriced model to zero', () => {
      const invalid = model()
      invalid.pricing.definition.base.input = '-1'
      const result = validate(
        { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
        { modelDraft: invalid },
      )
      expect(result.ok).toBe(false)
      expect(result.fields.pricing).toBeTruthy()
      expect(validate(
        { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
        { modelDraft: model() },
      ).ok).toBe(true)
    })

    it('maps duplicate variant IDs to the variants field', () => {
      const result = validate(
        { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
        {
          modelDraft: model({
            defaultVariant: 'dup',
            variants: [
              { ...model().variants[0]!, draftId: 'v-1', id: 'dup' },
              { ...model().variants[0]!, draftId: 'v-2', id: 'dup' },
            ],
          }),
        },
      )
      expect(result).toEqual({
        ok: false,
        message: '预设 ID 不能重复',
        fields: { variants: '预设 ID 不能重复' },
      })
    })

    // 每个出错字段都用一次真实草稿输入触发，直接核对字段归属而非逐条复述文案。
    it.each([
      ['variants empty', model({ variants: [] }), 'variants'],
      ['contextWindow', model({ contextWindow: '0' }), 'contextWindow'],
      ['maxOutputTokens', model({ maxOutputTokens: '0' }), 'maxOutputTokens'],
      ['inputLimit', model({ inputLimit: '0' }), 'inputLimit'],
      ['inputModalities duplicate', model({ inputModalities: ['TEXT', 'TEXT'] }), 'inputModalities'],
      ['modelId', model({ modelId: '   ' }), 'modelId'],
      ['variants effort', model({ reasoning: true, variants: [{ ...model().variants[0]!, reasoningEffort: 'a'.repeat(65) }] }), 'variants'],
      ['pricing', model({ pricing: {
        ...model().pricing,
        definition: { ...model().pricing.definition, base: { ...model().pricing.definition.base, input: '-1' } },
      } }), 'pricing'],
    ] as Array<[string, ModelDraft, string]>)('maps model failure %s to %s field only', (_name, modelDraft, field) => {
      const result = validate({ kind: 'model', mode: 'create', resourceKind: 'MODEL' }, { modelDraft })
      expect(result.ok).toBe(false)
      expect(Object.keys(result.fields)).toEqual([field])
      expect(result.fields[field as keyof typeof result.fields]).toMatch(/[\u4e00-\u9fff]/)
      expect(result.message).toMatch(/[\u4e00-\u9fff]/)
    })

    it.each([
      ['cooldown', 'cooldownSeconds', '2147483648'],
      ['cooldown format', 'cooldownSeconds', '-1'],
    ])('maps group %s failure to %s field', (_name, field, value) => {
      const result = validate(
        { kind: 'model', mode: 'create', resourceKind: 'GROUP' },
        { modelGroupDraft: {
          ...emptyModelGroupDraft(),
          name: 'g',
          members: [{ draftId: 'm1', modelName: 'model', variant: 'medium' }],
          [field]: value,
        } },
      )
      expect(result.ok).toBe(false)
      expect(Object.keys(result.fields)).toEqual([field])
    })

    it('maps fallbackStatusCodes range and duplicate failures to fallbackStatusCodes', () => {
      for (const codes of [[200], [429, 429]]) {
        const result = validate(
          { kind: 'model', mode: 'create', resourceKind: 'GROUP' },
          { modelGroupDraft: {
            ...emptyModelGroupDraft(),
            name: 'g',
            members: [{ draftId: 'm1', modelName: 'model', variant: 'medium' }],
            fallbackStatusCodes: codes,
          } },
        )
        expect(Object.keys(result.fields)).toEqual(['fallbackStatusCodes'])
      }
    })

    it.each([
      // 空 variant 是合法的「使用 model 默认」覆盖
      [agent({ tools: ['read', 'read'] }), 'tools'],
      [agent({ skillIds: Array.from({ length: 129 }, (_, index) => `skill-${index}`) }), 'skillIds'],
      [agent({ subagentIds: ['dev', 'dev'] }), 'subagentIds'],
      [agent({ defaultModelId: 'not-a-uuid' }), 'defaultModelId'],
      [agent({ driver: 'local', runtime: 'claude', environmentId: 'not-a-uuid' }), 'environmentId'],
    ] as Array<[AgentDraft, string]>)('maps invalid agent body %# to %s', (agentDraft, field) => {
      const result = validate({ kind: 'agent', mode: 'create' }, { agentDraft })
      expect(result.ok).toBe(false)
      expect(result.fields).toHaveProperty(field)
    })

    it('rejects missing provider/agent required fields before serialization', () => {
      expect(
        validate({ kind: 'provider', mode: 'create' }, { providerDraft: provider({ name: '' }) }).fields,
      ).toHaveProperty('name')
      expect(validate({ kind: 'agent', mode: 'create' }, { agentDraft: agent({ name: '' }) }).fields).toHaveProperty(
        'name',
      )
      expect(
        validate({ kind: 'agent', mode: 'create' }, { agentDraft: agent({ defaultModelId: '' }) }).fields,
      ).toHaveProperty('defaultModelId')
    })

    it('requires a configured model on agent edit', () => {
      expect(
        validate(
          { kind: 'agent', mode: 'edit', id: '1', name: 'assistant', expectedVersion: '1' },
          { agentDraft: agent({ defaultModelId: '' }) },
        ).fields,
      ).toHaveProperty('defaultModelId')
    })
  })
})

it('rejects duplicate normalized subagent names and self references before serialization', () => {
  const agents = [
    { id: 'one', name: 'pi' }, { id: 'two', name: ' ＰＩ ' },
  ] as AgentDTO[]
  const drafts = { providerDraft: provider(), modelDraft: model(), modelGroupDraft: emptyModelGroupDraft(), agentDraft: agent({ subagentIds: ['one', 'two'] }) }
  expect(validateResourceDraft({ kind: 'agent', mode: 'create' }, drafts, agents).fields).toHaveProperty('subagentIds')
  drafts.agentDraft.subagentIds = ['one']
  expect(validateResourceDraft({ kind: 'agent', mode: 'edit', id: 'one', name: 'pi', expectedVersion: '1' }, drafts, agents).fields).toHaveProperty('subagentIds')
})

it('validates the name of a model group first', () => {
  const modal = { kind: 'model', mode: 'create', resourceKind: 'GROUP' } as const
  expect(validate(modal, { modelGroupDraft: emptyModelGroupDraft() }).fields).toHaveProperty('name')
})

it.each([
  ['zh-CN', '请至少添加一个模型'],
  ['en-US', 'Add at least one model'],
] as const)('requires a model inline and on submit (%s)', (locale, message) => {
  setLocale(locale)
  const modelGroupDraft = { ...emptyModelGroupDraft(), name: 'group', members: [] }
  const view = render(createElement(ModelGroupMembersSection, {
    draft: modelGroupDraft, candidates: [], onChange: () => {},
  }))
  expect(view.getByText(message)).toBeInTheDocument()
  expect(validate({ kind: 'model', mode: 'create', resourceKind: 'GROUP' }, { modelGroupDraft }))
    .toEqual({ ok: false, message, fields: { group: message } })
  expect(() => toEditableModelGroup(modelGroupDraft)).toThrow(message)
})

describe('draft field validation regressions', () => {
  it('reports output limit above context on maxOutputTokens with context-exceeded wording', () => {
    setLocale('zh-CN')
    const result = validate(
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      { modelDraft: model({ contextWindow: '128000', maxOutputTokens: '200000' }) },
    )
    expect(result).toEqual({
      ok: false,
      message: '最大输出长度不能超过上下文窗口',
      fields: { maxOutputTokens: '最大输出长度不能超过上下文窗口' },
    })
  })

  it('reports input limit above context on inputLimit instead of contextWindow', () => {
    setLocale('zh-CN')
    const result = validate(
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      { modelDraft: model({ contextWindow: '128000', inputLimit: '200000' }) },
    )
    expect(result.ok).toBe(false)
    expect(result.fields.inputLimit).toBe('输入上限不能超过上下文窗口')
    expect(result.fields.contextWindow).toBeUndefined()
  })

  it('requires positive provider timeouts and treats blank create timeout as default', () => {
    setLocale('zh-CN')
    const zero = validate(
      { kind: 'provider', mode: 'create' },
      { providerDraft: provider({ modelCallTimeoutMillis: '0' }) },
    )
    expect(zero).toMatchObject({ ok: false, message: '模型调用超时必须是正整数毫秒' })
    expect(validate(
      { kind: 'provider', mode: 'create' },
      { providerDraft: provider({ modelCallTimeoutMillis: '' }) },
    ).ok).toBe(true)
  })

  it('rejects token limits and cooldown above 2147483647 on their own fields', () => {
    setLocale('zh-CN')
    expect(validate(
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      { modelDraft: model({ contextWindow: '2147483648', maxOutputTokens: '8192' }) },
    ).fields.contextWindow).toBeTruthy()
    expect(validate(
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      { modelDraft: model({ contextWindow: '2147483647', maxOutputTokens: '2147483648' }) },
    ).fields.maxOutputTokens).toBe('最大输出长度须为 1–2147483647 的整数')
    const cooldown = validate(
      { kind: 'model', mode: 'create', resourceKind: 'GROUP' },
      { modelGroupDraft: {
        ...emptyModelGroupDraft(),
        name: 'g',
        members: [{ draftId: 'm1', modelName: 'model', variant: 'medium' }],
        cooldownSeconds: '2147483648',
      } },
    )
    expect(cooldown.fields.cooldownSeconds).toBeTruthy()
  })

  it('rejects variant ids longer than 64 characters', () => {
    setLocale('zh-CN')
    const longId = 'v'.repeat(65)
    const modelResult = validate(
      { kind: 'model', mode: 'create', resourceKind: 'MODEL' },
      { modelDraft: model({ defaultVariant: longId, variants: [validVariant({ id: longId })] }) },
    )
    expect(modelResult).toMatchObject({ ok: false, fields: { variants: '预设 ID 不能超过 64 个字符' } })
    const groupResult = validate(
      { kind: 'model', mode: 'create', resourceKind: 'GROUP' },
      { modelGroupDraft: { ...emptyModelGroupDraft(), name: 'g', members: [{ draftId: 'm1', modelName: 'model', variant: longId }] } },
    )
    expect(groupResult).toMatchObject({ ok: false, fields: { group: '预设 ID 不能超过 64 个字符' } })
  })

  it('localizes structured duplicate conflicts and falls back for opaque local errors', () => {
    setLocale('zh-CN')
    expect(toUserFacingErrorMessage(new Error('config.limit.context must be a positive integer'), 'ai.catalog.validation.saveForm'))
      .toBe('保存失败，请检查表单后重试')
  })
})
