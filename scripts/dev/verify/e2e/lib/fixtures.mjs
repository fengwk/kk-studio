/** 可复用的合法请求体与配置矩阵行定义。 */

import { assert, assertExactFields, HttpError } from './http.mjs'

/** 单实例 E2E 默认目标 Environment 卡片名（与 e2e seed 的 tool-e2e 卡片对应）。 */
export const DEFAULT_DAEMON_ENV_NAME = 'tool-e2e'

/** 1×1 透明 PNG 测试图像。 */
export const TINY_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==',
  'base64',
)

/** 卡片 Daemon 配置，供 API 往返断言。 */
export function daemonConfigFixture(overrides = {}) {
  return {
    bashExecutable: '/bin/bash',
    lsp: {
      servers: {
        jdtls: {
          command: ['/usr/bin/jdtls'],
          extensions: ['.java'],
          rootMarkers: ['pom.xml'],
          firstMatchMarkers: ['.git'],
          enabled: false,
          env: { JAVA_TOOL_OPTIONS: '-Dfile.encoding=UTF-8' },
        },
      },
    },
    proxyUrl: 'http://127.0.0.1:7890',
    builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
    localAgent: { maxConcurrentSessions: 4 },
    ...overrides,
  }
}

/** 创建卡片：name 不可变，note 与 daemonConfig 是完整可编辑属性。 */
export function environmentCreateBody(name, overrides = {}) {
  return {
    name,
    note: 'e2e environment note',
    daemonConfig: daemonConfigFixture(),
    ...overrides,
  }
}

/** 带备注且从未连接的卡片响应的全部字段；没有值的可选字段不会出现。 */
export const OFFLINE_ENVIRONMENT_FIELDS = [
  'id', 'name', 'note', 'relayOnly', 'daemonConfig', 'status', 'statusExpiresAt',
  'configurationProblems', 'capabilities', 'version', 'createdAt', 'updatedAt',
]

/** 校验卡片配置的已知字段形状。 */
export function assertDaemonConfig(config) {
  assert(config && typeof config === 'object' && !Array.isArray(config), `daemonConfig must be an object: ${JSON.stringify(config)}`)
  assertExactFields(config, ['bashExecutable', 'lsp', 'proxyUrl', 'builtinAgentsMdPaths', 'localAgent'], 'daemonConfig')
  assert(config.localAgent?.maxConcurrentSessions === 4, 'localAgent must default to four sessions')
  assert(
    config.bashExecutable === '/bin/bash',
    `bashExecutable must round-trip: ${config.bashExecutable}`,
  )
  assert(
    config.proxyUrl === 'http://127.0.0.1:7890',
    `proxyUrl must round-trip: ${config.proxyUrl}`,
  )
  assert(Array.isArray(config.builtinAgentsMdPaths), 'builtinAgentsMdPaths must be an array')
  const jdtls = config.lsp?.servers?.jdtls
  assert(jdtls, `jdtls server must round-trip: ${JSON.stringify(config.lsp)}`)
  assert(
    Array.isArray(jdtls.command)
      && jdtls.command.length === 1
      && jdtls.command[0] === '/usr/bin/jdtls',
    `command must round-trip: ${JSON.stringify(jdtls.command)}`,
  )
  assert(
    jdtls.extensions?.[0] === '.java'
      && jdtls.rootMarkers?.[0] === 'pom.xml'
      && jdtls.firstMatchMarkers?.[0] === '.git',
    `nested marker lists must round-trip: ${JSON.stringify(jdtls)}`,
  )
  assert(jdtls.enabled === false, 'disabled server must remain in Studio')
  assert(jdtls.env?.JAVA_TOOL_OPTIONS === '-Dfile.encoding=UTF-8', 'LSP env must round-trip')
}

/**
 * 把 Model 逻辑名编码为 catalog 路径 tail：按 `/` 分段编码，保留逻辑名中的路径层级。
 *
 * <p>Model 名称是单一全局身份且允许包含斜杠；不能只对整串调用 `encodeURIComponent` 生成 `%2F`，
 * 也不能直接拼接未编码的空格或其他保留字符。
 */
export function encodePathTail(value) {
  return String(value).split('/').map(encodeURIComponent).join('/')
}

/**
 * 完整价格定义：基础费率、固定三类互斥规则与按日期生效的价格定义。
 *
 * <p>所有价格与倍率在 wire 上都是十进制字符串；普通缺价由服务端归一化为 0，reasoning=null 表示跟随
 * output。未定价由 pricing=null 表示，与明确的全零价格不同。
 */
export function basePricing(overrides = {}) {
  return {
    base: {
      input: '1',
      output: '2',
      cacheRead: '0',
      cacheWrite: '0',
      cacheWriteByTtl: {},
      reasoning: null,
      ...(overrides.base ?? {}),
    },
    rules: overrides.rules ?? [],
    changes: overrides.changes ?? [],
  }
}

export function baseModelConfig(overrides = {}) {
  const { abilities, ...rest } = overrides
  return {
    limit: { context: 4096, output: 512 },
    abilities: {
      tools: true,
      reasoning: false,
      midConversationSystemMessages: false,
      messageLevelEffort: false,
      inputModalities: ['TEXT'],
      ...abilities,
    },
    pricing: basePricing(),
    defaultVariant: 'default',
    variants: [{ id: 'default', promptCacheRetention: 'NONE' }],
    ...rest,
  }
}

/** Pi 基础快照与 E2E 种子的 variant 预期均必须覆盖完整目录。 */
export function seedCatalogWithVariants(models, variantsByName) {
  assert(Object.keys(variantsByName).length === models.length, 'variant fixture size mismatch')
  return models.map((model) => {
    const variants = variantsByName[model.name]
    assert(Array.isArray(variants), `missing variant fixture for ${model.name}`)
    return { ...model, config: { ...model.config, variants } }
  })
}

/**
 * 把种子目录（持久化形态：variant 允许省略 `protocolOptionsJson`，abilities 允许省略新增能力）规范化为公开读取契约的
 * canonical 形态。
 *
 * <p>产品读取路径（`ModelRuntimeConfigParser`）对每个 variant 统一返回 `protocolOptionsJson` 字符串，其中 null / 空选项
 * 等价于 `{}`；abilities 的新增布尔能力在持久化缺省时公开为 false，显式声明值原样保留；其它字段一概不改写、不丢弃。
 */
export function canonicalSeedCatalog(models) {
  return models.map((model) => ({
    ...model,
    config: {
      ...model.config,
      abilities: {
        ...model.config.abilities,
        midConversationSystemMessages:
          model.config.abilities?.midConversationSystemMessages ?? false,
        messageLevelEffort: model.config.abilities?.messageLevelEffort ?? false,
      },
      variants: model.config.variants.map((variant) => ({
        ...variant,
        protocolOptionsJson: variant.protocolOptionsJson ?? '{}',
      })),
    },
  }))
}

/**
 * Model config 校验矩阵。
 * ok=true 期望 2xx；ok=false 期望 4xx，锁定 expectCode 与 message。
 */
export function modelConfigMatrix() {
  const good = () => baseModelConfig()
  return [
    // 严格 JSON 文本边界：拒绝格式错误/重复键，以及绕过字符串传输的对象值。
    ...[
      ['malformed', '{invalid}'],
      ['duplicate_keys', '{"a":1,"a":2}'],
      ['non_object', '[]'],
      ['trailing_token', '{} true'],
      ['non_string', { temperature: 0.5 }],
    ].map(([suffix, protocolOptionsJson]) => ({
      id: `invalid.protocol_options_${suffix}`,
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /protocolOptionsJson/,
      title: `protocolOptionsJson 严格边界：${suffix}`,
      build: () => baseModelConfig({
        variants: [{ id: 'default', promptCacheRetention: 'NONE', protocolOptionsJson }],
      }),
    })),
    {
      id: 'valid.minimal',
      ok: true,
      title: '最小合法 config',
      build: () => good(),
    },
    {
      id: 'valid.pricing_rules',
      ok: true,
      title: '基础费率、三类定价规则与日期计划',
      build: () =>
        baseModelConfig({
          pricing: basePricing({
            base: {
              input: '1.25',
              output: '2.5',
              cacheRead: '0.5',
              cacheWrite: '1',
              cacheWriteByTtl: { 3600: '1.5' },
              reasoning: null,
            },
            rules: [
              { type: 'input_token_range', minInputTokens: 100000, input: '2' },
              {
                type: 'time_multiplier',
                start: '09:00',
                end: '18:00',
                timezone: 'UTC',
                weekdays: [1, 2, 3, 4, 5],
                factor: '1.25',
              },
              { type: 'service_tier_multiplier', serviceTier: 'batch', factor: '0.5' },
            ],
            changes: [{
              from: '2030-01-01',
              base: {
                input: '1.5',
                output: '3',
                cacheRead: '0.5',
                cacheWrite: '1',
                cacheWriteByTtl: { 3600: '1.5' },
                reasoning: null,
              },
              rules: [],
            }],
          }),
        }),
    },
    {
      id: 'valid.unpriced',
      ok: true,
      title: 'pricing=null 表示未配置价格',
      build: () => baseModelConfig({ pricing: null }),
    },
    {
      id: 'valid.reasoning_variants',
      ok: true,
      title: 'reasoning + 多 variant',
      build: () =>
        baseModelConfig({
          abilities: { tools: true, reasoning: true, inputModalities: ['TEXT', 'IMAGE'] },
          defaultVariant: 'medium',
          variants: [
            { id: 'off', promptCacheRetention: 'NONE' },
            { id: 'low', reasoningEffort: 'low', promptCacheRetention: 'NONE' },
            { id: 'medium', reasoningEffort: 'medium', promptCacheRetention: 'NONE' },
            { id: 'high', reasoningEffort: 'high', promptCacheRetention: 'NONE' },
          ],
        }),
    },
    {
      id: 'valid.explicit_off_variant',
      ok: true,
      title: '显式 off variant',
      build: () =>
        baseModelConfig({
          abilities: { tools: true, reasoning: true, inputModalities: ['TEXT'] },
          defaultVariant: 'off',
          variants: [
            { id: 'off', reasoningEffort: 'off', promptCacheRetention: 'NONE' },
            { id: 'high', reasoningEffort: 'high', promptCacheRetention: 'NONE' },
          ],
        }),
    },
    {
      id: 'valid.null_effort_uses_protocol_default',
      ok: true,
      title: 'reasoning + 未声明 effort（协议默认）',
      build: () =>
        baseModelConfig({
          abilities: { tools: true, reasoning: true, inputModalities: ['TEXT'] },
          defaultVariant: 'default',
          variants: [
            { id: 'default', promptCacheRetention: 'NONE' },
            { id: 'high', reasoningEffort: 'high', promptCacheRetention: 'NONE' },
          ],
        }),
    },
    {
      id: 'invalid.effort_without_reasoning_ability',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /reasoningEffort.*reasoning|reasoning.*false/i,
      title: 'reasoning=false 但 variant 仍声明 effort',
      build: () =>
        baseModelConfig({
          abilities: { tools: true, reasoning: false, inputModalities: ['TEXT'] },
          variants: [{ id: 'default', reasoningEffort: 'high', promptCacheRetention: 'NONE' }],
        }),
    },
    {
      id: 'invalid.defaultVariant_mismatch',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /defaultVariant must match/i,
      title: 'defaultVariant 不在 variants',
      build: () => baseModelConfig({ defaultVariant: 'missing' }),
    },
    {
      id: 'invalid.empty_variants',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /variant/i,
      title: 'variants 为空',
      build: () => baseModelConfig({ variants: [] }),
    },
    {
      id: 'invalid.context_non_positive',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /context|limit/i,
      title: 'context <= 0',
      build: () => baseModelConfig({ limit: { context: 0, output: 1 } }),
    },
    {
      id: 'invalid.output_gt_context',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /output|context|limit/i,
      title: 'output > context',
      build: () => baseModelConfig({ limit: { context: 100, output: 200 } }),
    },
    {
      id: 'invalid.pricing_numeric',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /config\.pricing\.base\.input has an invalid value/,
      title: '价格必须是十进制字符串而非 JSON 数值',
      build: () => baseModelConfig({ pricing: basePricing({ base: { input: 1 } }) }),
    },
    {
      id: 'invalid.pricing_negative',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /negative|pricing|input/i,
      title: '价格为负',
      build: () => baseModelConfig({ pricing: basePricing({ base: { output: '-1' } }) }),
    },
    {
      id: 'invalid.empty_modalities',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /modalit|abilities/i,
      title: 'inputModalities 为空',
      build: () =>
        baseModelConfig({
          abilities: { tools: true, reasoning: false, inputModalities: [] },
        }),
    },
    {
      id: 'invalid.duplicate_variant_id',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /duplicate|variant/i,
      title: 'variant id 重复',
      build: () =>
        baseModelConfig({
          variants: [
            { id: 'default', promptCacheRetention: 'NONE' },
            { id: 'default', reasoningEffort: 'high', promptCacheRetention: 'NONE' },
          ],
        }),
    },
    {
      id: 'invalid.missing_config',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /config/i,
      title: '缺少 config',
      build: () => null,
      rawBody: true,
    },
    {
      id: 'invalid.variant_blank_id',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /variant|id|blank/i,
      title: 'variant id 空白',
      build: () =>
        baseModelConfig({
          variants: [{ id: ' ', promptCacheRetention: 'NONE' }],
        }),
    },
    {
      id: 'invalid.unknown_variant_field',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /config\.variants\[0\]\.temperature is not allowed/,
      title: '未知 variant 字段被拒绝',
      build: () =>
        baseModelConfig({
          variants: [{ id: 'default', promptCacheRetention: 'NONE', temperature: 0.5 }],
        }),
    },
    {
      id: 'invalid.oversized_reasoning_effort',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /reasoningEffort|variant/i,
      title: 'reasoningEffort 超过长度限制',
      build: () =>
        baseModelConfig({
          variants: [{ id: 'default', promptCacheRetention: 'NONE', reasoningEffort: 'x'.repeat(65) }],
        }),
    },
    {
      id: 'invalid.missing_prompt_cache_retention',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /promptCacheRetention.*required/i,
      title: '缺少 promptCacheRetention',
      build: () =>
        baseModelConfig({
          variants: [{ id: 'default' }],
        }),
    },
    {
      id: 'invalid.unsupported_prompt_cache_retention',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /config\.variants\[0\]\.promptCacheRetention has an invalid value/,
      title: '非法 promptCacheRetention 档位',
      build: () =>
        baseModelConfig({
          variants: [{ id: 'default', promptCacheRetention: 'UNSUPPORTED' }],
        }),
    },
  ]
}

/**
 * Agent create DTO 校验矩阵：字段与错误来自当前扁平 Agent API 契约。
 */
export function agentConfigMatrix() {
  return [
    {
      id: 'valid.empty_lists',
      ok: true,
      title: '空 tools/skillIds/subagentIds，不使用项目技能',
      build: () => ({
        tools: [],
        skillIds: [],
        useProjectSkills: false,
        subagentIds: [],
      }),
      assertCreated: (agent) => {
        assert(
          Array.isArray(agent.tools)
            && agent.tools.length === 0
            && Array.isArray(agent.skillIds)
            && agent.skillIds.length === 0
            && agent.useProjectSkills === false
            && Array.isArray(agent.subagentIds)
            && agent.subagentIds.length === 0,
          `unexpected Agent flat config shape: ${JSON.stringify(agent)}`,
        )
      },
    },
    {
      id: 'valid.project_skills',
      ok: true,
      title: '使用项目技能',
      build: () => ({
        useProjectSkills: true,
      }),
      assertCreated: (agent) => {
        assert(
          agent.useProjectSkills === true && Array.isArray(agent.skillIds) && agent.skillIds.length === 0,
          `project skills must round-trip without library selections: ${JSON.stringify(agent)}`,
        )
      },
    },
    {
      id: 'invalid.missing_tools',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /tools is required/,
      title: 'tools 必填',
      build: () => ({
        tools: undefined,
      }),
    },
    {
      id: 'invalid.missing_skill_ids',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /skillIds is required/,
      title: 'skillIds 必填',
      build: () => ({
        skillIds: undefined,
      }),
    },
    {
      id: 'invalid.missing_use_project_skills',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /useProjectSkills is required/,
      title: 'useProjectSkills 必填',
      build: () => ({
        useProjectSkills: undefined,
      }),
    },
    {
      id: 'invalid.missing_allow_delegation',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /allowDelegation is required/,
      title: 'allowDelegation 必填',
      build: () => ({ allowDelegation: undefined }),
    },
    {
      id: 'invalid.missing_subagents',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /subagentIds is required/,
      title: 'subagentIds 必填',
      build: () => ({
        subagentIds: undefined,
      }),
    },
    {
      id: 'invalid.unknown_tool',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /unknown agent tool/i,
      title: '未知 tool name',
      build: () => ({
        tools: ['definitely_not_a_real_tool'],
      }),
    },
    {
      id: 'invalid.duplicate_skill',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /skillIds must not contain duplicates/,
      title: 'skillIds 重复',
      build: () => ({
        skillIds: [
          '00000000-0000-4000-8000-000000000003',
          '00000000-0000-4000-8000-000000000003',
        ],
      }),
    },
    {
      id: 'invalid.unknown_skill',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /skill reference is unavailable/,
      title: '未知技能 UUID 引用',
      build: () => ({
        skillIds: ['00000000-0000-4000-8000-000000000004'],
      }),
    },
    {
      id: 'invalid.duplicate_subagent',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /subagentIds must not contain duplicates/,
      title: 'subagentIds 重复',
      build: () => ({
        subagentIds: [
          '00000000-0000-4000-8000-000000000001',
          '00000000-0000-4000-8000-000000000001',
        ],
      }),
    },
    {
      id: 'invalid.unknown_subagent',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /model or active subagent reference is unavailable/,
      title: '未知 subagent UUID 引用',
      build: () => ({
        subagentIds: ['00000000-0000-4000-8000-000000000002'],
      }),
    },
    {
      id: 'invalid.unknown_field_rejected',
      ok: false,
      expectStatus: 400,
      expectCode: 'validation',
      messageIncludes: /unexpected is not allowed/,
      title: '未知顶层字段拒绝',
      build: () => ({
        unexpected: true,
      }),
    },
  ]
}

export function providerCreateBody(suffix) {
  return {
    name: `e2e-provider-${suffix}`,
    description: 'e2e provider',
    providerType: 'openai',
    baseUrl: 'https://example.com/v1',
    credential: { operation: 'SET', value: 'sk-e2e-test' },
    modelCallTimeoutMillis: '1800000',
    modelCallIdleTimeoutMillis: '120000',
  }
}

/**
 * Provider PUT 是完整可编辑资源替换：不含不可变的 `name`/`providerType`，凭据通过 SecretUpdate 表达。
 * `overrides` 可替换 `modelHttpRetryStatusCodes`；省略该键即按整体替换写入 null（继承系统名单）。
 */
export function providerUpdateBody(overrides = {}) {
  return {
    description: 'e2e provider updated',
    baseUrl: 'https://example.com/v1',
    credential: { operation: 'KEEP' },
    modelCallTimeoutMillis: '1800000',
    modelCallIdleTimeoutMillis: '120000',
    ...overrides,
  }
}

/**
 * Environment fixture：创建一次性卡片并返回权威资源。
 *
 * <p>创建请求必须携带完整 daemonConfig；用例只依赖卡片的 id 与 CAS version。
 */
export async function createEnvironmentFixture(ctx, name, overrides = {}) {
  const { json } = await ctx.call(
    'POST',
    '/api/platform/environments',
    environmentCreateBody(name, overrides),
  )
  const card = json
  assert(
    card && typeof card === 'object' && card.id && card.version != null && card.daemonConfig,
    'created environment must expose id, version and daemonConfig',
  )
  return card
}

/**
 * Environment fixture 清理：先读回权威版本，再用它做 CAS 删除。
 *
 * <p>环境已经不存在（404）视为清理完成；其它 canonical 错误原样抛出，既不用陈旧版本盲删，也不静默吞掉失败。
 */
export async function deleteEnvironmentFixture(ctx, environmentId) {
  const path = `/api/platform/environments/${encodeURIComponent(environmentId)}`
  let card
  try {
    const { json } = await ctx.call('GET', path)
    card = json
  } catch (error) {
    if (error instanceof HttpError && error.status === 404) {
      // 只有 not_found 信封表示已清理完成，其它 404 形状原样失败。
      let problem = null
      try {
        problem = JSON.parse(error.body)
      } catch {
        problem = null
      }
      if (problem?.code === 'not_found') {
        return
      }
    }
    throw error
  }
  await ctx.call(
    'DELETE',
    `${path}?expectedVersion=${encodeURIComponent(String(card.version))}`,
  )
}

/** Agent fixture 清理：按权威目录版本直接删除（无历史引用物理删，有历史引用软删）。 */
export async function deleteAgentFixture(ctx, agentName) {
  if (!agentName) return
  const base = '/api/platform/agents'
  const { json } = await ctx.call('GET', base)
  assert(Array.isArray(json), 'Agent list must be an array during cleanup')
  const agent = json.find((item) => item.name === agentName)
  if (!agent) return
  await ctx.call(
    'DELETE',
    `${base}/${agent.id}?expectedVersion=${encodeURIComponent(String(agent.version))}`,
  )
}
