import assert from 'node:assert/strict'
import test from 'node:test'

import { ALL_CASES } from '../run-matrix.mjs'
import {
  REAL_MODEL_DEFINITIONS,
  MINIMAX_ANTHROPIC_M3,
} from '../lib/real-models.mjs'
import {
  MIN_CACHE_PREFIX_BYTES,
  buildCachePrefix,
  buildTextCacheSystemPrompt,
  assertAssistantUsage,
  assertProviderUsageAlgebra,
  DEFAULT_BUILTIN_MODEL_ID,
  collectTaskToolResults,
  taskResultDetails,
  delegatedChildFacts,
  resolveBuiltinModelDef,
  sanitizeArtifact,
  safeDiagnosticJson,
  subagentResults,
  subagentResumedAnswer,
  summarizeThreadHistory,
  resolveRealModel,
  requireSharedRealModel,
  runRealReasoningLevelsSmoke,
} from '../cases/real.mjs'

test('八个指定 real case 正确注册到 case registry', () => {
  // 测试意图：确保四个声明式模型文本+缓存 case 和四个多推理级别烟雾 case 正确注册，注册表保持干净且可单独 --only 运行。
  const caseIds = ALL_CASES.map((c) => c.id)

  const expectedTextCacheIds = [
    'real.text_cache.google_gemini',
    'real.text_cache.openai_responses',
    'real.text_cache.minimax_anthropic',
    'real.text_cache.deepseek_chat',
  ]
  for (const id of expectedTextCacheIds) {
    assert.equal(caseIds.includes(id), true, `missing text cache case: ${id}`)
  }

  const expectedReasoningLevelsIds = [
    'real.reasoning_levels.google_gemini',
    'real.reasoning_levels.openai_responses',
    'real.reasoning_levels.minimax_anthropic',
    'real.reasoning_levels.deepseek_chat',
  ]
  for (const id of expectedReasoningLevelsIds) {
    assert.equal(caseIds.includes(id), true, `missing reasoning levels case: ${id}`)
  }

})

test('真实用例矩阵 capability 声明严格对齐规范（text_cache/reasoning_levels 仅 real，tool 与 delegation 需 real+tools）', () => {
  // 测试意图：验证用例依赖的前置条件声明准确无误，避免无工具环境误跑工具测试或真实工具 case 遗漏 tools capability 标记。
  for (const def of REAL_MODEL_DEFINITIONS) {
    const textCacheCase = ALL_CASES.find((c) => c.id === `real.text_cache.${def.idSuffix}`)
    assert.ok(textCacheCase, `text cache case not found for ${def.idSuffix}`)
    assert.equal(textCacheCase.level, 'L2')
    assert.deepEqual([...textCacheCase.requires].sort(), ['real'])

    const reasoningCase = ALL_CASES.find((c) => c.id === `real.reasoning_levels.${def.idSuffix}`)
    assert.ok(reasoningCase, `reasoning levels case not found for ${def.idSuffix}`)
    assert.equal(reasoningCase.level, 'L2')
    assert.deepEqual([...reasoningCase.requires].sort(), ['real'])

  }

  const delegationCase = ALL_CASES.find((c) => c.id === 'real.task_delegation')
  assert.ok(delegationCase, 'real.task_delegation missing')
  assert.deepEqual([...delegationCase.requires].sort(), ['real', 'tools'])

  const stopCase = ALL_CASES.find((c) => c.id === 'real.stop_partial_continue')
  assert.ok(stopCase, 'real.stop_partial_continue missing')
  assert.deepEqual([...stopCase.requires].sort(), ['real'])

  const daemonReadyCase = ALL_CASES.find((c) => c.id === 'daemon.ready')
  assert.ok(daemonReadyCase, 'daemon.ready missing')
  assert.deepEqual([...daemonReadyCase.requires].sort(), ['tools'])
  assert.ok(daemonReadyCase.docs.includes('--with-tools'))
  assert.ok(daemonReadyCase.docs.includes('--daemon-env NAME'))

  const readTurnCase = ALL_CASES.find((c) => c.id === 'tool.read_turn')
  assert.ok(readTurnCase, 'tool.read_turn missing')
  assert.deepEqual([...readTurnCase.requires].sort(), ['real', 'storage', 'tools'])
})

test('真实文本缓存 case 文案契约：Google 明确只观测 cache hit 且由单测覆盖映射，其余模型保持强断言', () => {
  // 测试意图：验证 Google Gemini implicit cache 机会性能力与其余三家强断言在文档描述中的清晰分流。
  const googleCase = ALL_CASES.find((c) => c.id === 'real.text_cache.google_gemini')
  assert.ok(googleCase, 'real.text_cache.google_gemini missing')
  assert.ok(
    googleCase.docs.includes(
      'Google Gemini implicit cache 为服务端机会性能力，只观测 cache hit，确定性 cachedContentTokenCount 映射由 provider 单测覆盖',
    ),
    `google text cache docs mismatch: ${googleCase.docs}`,
  )
  assert.equal(
    googleCase.docs.includes('最终要求至少一个 follow-up cacheReadTokens > 0'),
    false,
    `google text cache docs must not assert cacheReadTokens > 0: ${googleCase.docs}`,
  )

  const otherCacheSuffixes = ['openai_responses', 'minimax_anthropic', 'deepseek_chat']
  for (const suffix of otherCacheSuffixes) {
    const c = ALL_CASES.find((item) => item.id === `real.text_cache.${suffix}`)
    assert.ok(c, `real.text_cache.${suffix} missing`)
    assert.ok(
      c.docs.includes('最终要求至少一个 follow-up cacheReadTokens > 0'),
      `${suffix} text cache docs must retain cacheReadTokens > 0 assertion: ${c.docs}`,
    )
  }
  // 测试意图：每个 case 仅声明自身调用预算与缓存策略，Google 观测、其他强制命中。
  for (const def of REAL_MODEL_DEFINITIONS) {
    const docs = ALL_CASES.find((c) => c.id === `real.text_cache.${def.idSuffix}`).docs
    const google = def.providerType === 'google'
    assert.match(docs, /--real 或 --real-model/)
    assert.ok(docs.includes(`最多 ${google ? 2 : 4} 次请求，不自动加重试`))
    assert.ok(docs.includes(`cachePolicy=${google ? 'observed' : 'required'}`))
  }
})

test('四指定模型声明式定义与 seed/credential 公共契约完全一致', () => {
  // 测试意图：验证模型定义与并行切片所实现的 seed 及供应商配置契约完全一致，确保 providerName、modelName、variant 及 providerType 无拼写偏离。
  assert.equal(REAL_MODEL_DEFINITIONS.length, 4)

  const google = REAL_MODEL_DEFINITIONS.find((d) => d.idSuffix === 'google_gemini')
  assert.deepEqual(google, {
    idSuffix: 'google_gemini',
    title: 'Google Gemini',
    providerName: 'google',
    modelName: 'gemini-3.8-flash',
    variant: 'minimal',
    variants: ['minimal', 'low', 'medium', 'high'],
    providerType: 'google',
    imageInput: true,
  })

  const openai = REAL_MODEL_DEFINITIONS.find((d) => d.idSuffix === 'openai_responses')
  assert.deepEqual(openai, {
    idSuffix: 'openai_responses',
    title: 'OpenAI Responses',
    providerName: 'openai',
    modelName: 'gpt-6-luna',
    variant: 'off',
    variants: ['off', 'low', 'medium', 'high', 'xhigh', 'max'],
    providerType: 'openai_responses',
    imageInput: true,
  })

  const minimax = REAL_MODEL_DEFINITIONS.find((d) => d.idSuffix === 'minimax_anthropic')
  assert.deepEqual(minimax, {
    idSuffix: 'minimax_anthropic',
    title: 'MiniMax Anthropic',
    providerName: 'minimax-anthropic',
    modelName: 'MiniMax-M3',
    variant: 'off',
    variants: ['off', 'minimal', 'low', 'medium', 'high'],
    providerType: 'anthropic',
    imageInput: true,
  })

  const deepseek = REAL_MODEL_DEFINITIONS.find((d) => d.idSuffix === 'deepseek_chat')
  assert.deepEqual(deepseek, {
    idSuffix: 'deepseek_chat',
    title: 'DeepSeek Chat',
    providerName: 'deepseek',
    modelName: 'deepseek-v4.1-flash',
    variant: 'off',
    variants: ['off', 'low', 'high', 'max'],
    providerType: 'openai',
  })

  assert.equal(MINIMAX_ANTHROPIC_M3, minimax)
})

test('prompt cache 确定性前缀与 system prompt 尺寸满足 >=16KiB 边界', () => {
  // 测试意图：验证 system prompt 前缀大小满足各类大模型 Prompt Caching 的最低 token/byte 门槛（>= 16KiB = 16384 bytes），并具备严格 marker 回复约束。
  assert.equal(MIN_CACHE_PREFIX_BYTES, 16384)

  const prefix1 = buildCachePrefix()
  const prefix2 = buildCachePrefix()
  assert.equal(prefix1, prefix2, 'prefix must be deterministic across calls')
  assert.ok(
    Buffer.byteLength(prefix1, 'utf8') >= 16384,
    `prefix size in bytes must be >= 16384, got: ${Buffer.byteLength(prefix1, 'utf8')}`,
  )

  const prompt = buildTextCacheSystemPrompt()
  assert.ok(
    Buffer.byteLength(prompt, 'utf8') >= 16384,
    `system prompt size in bytes must be >= 16384, got: ${Buffer.byteLength(prompt, 'utf8')}`,
  )
  assert.ok(prompt.includes('Strict Instruction:'), 'system prompt must include strict instruction')
  assert.ok(prompt.includes('exact marker text'), 'system prompt must enforce exact marker emission')
})

test('assertAssistantUsage 严格校验 ModelUsage 计数、nullable 原始报告与 TTL 拆分', () => {
  // 测试意图：验证当前 ModelUsage schema（四个非负安全计数、两个 nullable 原始报告、可选 TTL 拆分），
  // 并确认 requirePositiveIO 使用分类输入总和与已含 reasoning 的输出总量判定真实用量。
  const validUsage = {
    inputTokens: 100,
    outputTokens: 60,
    cacheReadTokens: 50,
    cacheWriteTokens: 15,
    cacheWriteByTtl: { 300: 10, 3600: 5 },
    reasoningTokens: 30,
    providerTotalTokens: 225, // 100 + 50 + 15 + 60
  }

  assert.doesNotThrow(() => assertAssistantUsage(validUsage))
  assert.doesNotThrow(() => assertAssistantUsage(validUsage, { requirePositiveIO: true }))

  // 空 TTL 拆分表示未知分布，不参与守恒，但 cacheWriteTokens 仍然有效。
  assert.doesNotThrow(() => assertAssistantUsage({ ...validUsage, cacheWriteByTtl: {} }))

  // 缺少或显式为 null 的必填计数必须拒绝。
  const missingField = { ...validUsage }
  delete missingField.cacheReadTokens
  assert.throws(
    () => assertAssistantUsage(missingField),
    /cacheReadTokens must be a non-negative safe integer/,
  )
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, inputTokens: null }),
    /inputTokens must be a non-negative safe integer/,
  )

  // 负数、浮点数与非安全整数必须拒绝。
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, inputTokens: -1 }),
    /inputTokens must be a non-negative safe integer/,
  )
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, outputTokens: 10.5 }),
    /outputTokens must be a non-negative safe integer/,
  )
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, cacheReadTokens: Number.MAX_SAFE_INTEGER + 1 }),
    /cacheReadTokens must be a non-negative safe integer/,
  )

  // nullable 原始报告允许显式 null，但不允许负数。
  assert.doesNotThrow(() =>
    assertAssistantUsage({ ...validUsage, reasoningTokens: null, providerTotalTokens: null }),
  )
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, providerTotalTokens: -1 }),
    /providerTotalTokens must be a non-negative safe integer/,
  )

  // reasoning 是 output 的子集，不能大于 output。
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, outputTokens: 20, reasoningTokens: 21 }),
    /reasoningTokens must not exceed outputTokens/,
  )

  // TTL 拆分结构非法或总量不守恒必须拒绝。
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, cacheWriteByTtl: [] }),
    /cacheWriteByTtl must be an object/,
  )
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, cacheWriteByTtl: { 0: 15 } }),
    /canonical positive seconds/,
  )
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, cacheWriteByTtl: { '01': 15 } }),
    /canonical positive seconds/,
  )
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, cacheWriteByTtl: { 300: 10 } }),
    /cacheWriteByTtl must sum to cacheWriteTokens/,
  )
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, cacheWriteByTtl: { 300: -1, 3600: 16 } }),
    /non-negative safe integer/,
  )

  // requirePositiveIO：分类输入 input+cacheRead+cacheWrite > 0，输出 outputTokens > 0。
  assert.throws(
    () =>
      assertAssistantUsage(
        {
          ...validUsage,
          inputTokens: 0,
          cacheReadTokens: 0,
          cacheWriteTokens: 0,
          cacheWriteByTtl: {},
        },
        { requirePositiveIO: true },
      ),
    /inputTokens must be > 0/,
  )
  // cacheRead 或 cacheWrite 单独为正即可满足输入事实有效性。
  assert.doesNotThrow(() =>
    assertAssistantUsage(
      { ...validUsage, inputTokens: 0, cacheWriteTokens: 0, cacheWriteByTtl: {} },
      { requirePositiveIO: true },
    ),
  )
  assert.doesNotThrow(() =>
    assertAssistantUsage(
      { ...validUsage, inputTokens: 0, cacheReadTokens: 0, outputTokens: 20, reasoningTokens: 0 },
      { requirePositiveIO: true },
    ),
  )
  assert.throws(
    () => assertAssistantUsage({ ...validUsage, outputTokens: 0, reasoningTokens: 0 }, { requirePositiveIO: true }),
    /outputTokens must be > 0/,
  )

  // requirePositiveIO: false 时允许全零。
  assert.doesNotThrow(() =>
    assertAssistantUsage(
      {
        inputTokens: 0,
        outputTokens: 0,
        cacheReadTokens: 0,
        cacheWriteTokens: 0,
        reasoningTokens: null,
        providerTotalTokens: null,
      },
      { requirePositiveIO: false },
    ),
  )
})

test('sanitizeArtifact 递归脱敏，彻底杜绝敏感凭据与 base URL 泄漏到 artifact', () => {
  // 测试意图：验证 artifact 脱敏工具无论遇到何种嵌套层级的对象或字符串，都能可靠替换掉 apiKey、secret、password、baseUrl、Bearer 与完整 HTTP URL，确保测试产物安全合规。
  const dirtyData = {
    threadId: '00000000-0000-0000-0000-000000000001',
    status: 'IDLE',
    provider: {
      name: 'minimax-anthropic',
      baseUrl: 'https://api.minimaxi.chat/v1',
      apiKey: 'sk-abcdef1234567890',
      nestedAuth: {
        password: 'super-secret-password',
        rawToken: 'eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9',
      },
    },
    message: 'Check download at https://example.com/blob/123 for detail',
    endpointUrl: 'http://localhost:8080/api',
    diagnostic: 'TEST_OPENAI_API_KEY=short-secret Bearer bearer-value',
    usage: {
      inputTokens: 120,
    },
  }

  const cleaned = sanitizeArtifact(dirtyData)
  assert.equal(cleaned.threadId, '00000000-0000-0000-0000-000000000001')
  assert.equal(cleaned.status, 'IDLE')
  assert.equal(cleaned.provider.name, 'minimax-anthropic')
  assert.equal(cleaned.provider.baseUrl, '[REDACTED]')
  assert.equal(cleaned.provider.apiKey, '[REDACTED]')
  assert.equal(cleaned.provider.nestedAuth.password, '[REDACTED]')
  assert.equal(cleaned.provider.nestedAuth.rawToken, '[REDACTED]')
  assert.equal(cleaned.endpointUrl, '[REDACTED_URL]')
  assert.equal(
    cleaned.diagnostic,
    'TEST_OPENAI_API_KEY=[REDACTED] Bearer [REDACTED]',
  )
  assert.equal(
    cleaned.message,
    'Check download at [REDACTED_URL] for detail',
  )
  assert.equal(cleaned.usage.inputTokens, 120)
})

test('resolveRealModel 与安全 resolver 校验 catalog 契约，失败时仅暴露公开 DTO', async () => {
  // 测试意图：验证在缺失 Provider、providerType 错配、未配置凭证或缺少 baseUrl 时，异常消息只引用公开 DTO 字段，不会泄露任何未授权敏感信息。
  const mockProviders = [
    {
      name: 'google',
      providerType: 'google',
      credential: { configured: true },
      baseUrl: 'https://generativelanguage.googleapis.com',
      version: '1',
    },
    {
      name: 'openai',
      providerType: 'openai_responses',
      credential: { configured: false }, // 未配置
      baseUrl: 'https://api.openai.com/v1',
      version: '1',
    },
  ]

  const mockModels = [
    {
      providerName: 'google',
      name: 'gemini-3.8-flash',
      config: {
        defaultVariant: 'minimal',
        variants: [
          { id: 'minimal' },
          { id: 'low' },
          { id: 'medium' },
          { id: 'high' },
        ],
      },
    },
  ]

  const fakeCtx = {
    async call(method, url) {
      if (url.startsWith('/api/platform/providers')) {
        return { json: mockProviders }
      }
      if (url.startsWith('/api/platform/models')) {
        return { json: mockModels }
      }
      throw new Error(`unexpected url: ${url}`)
    },
  }

  // 1. Google 成功解析
  const resolved = await resolveRealModel(fakeCtx, REAL_MODEL_DEFINITIONS[0])
  assert.equal(resolved.providerName, 'google')
  assert.equal(resolved.modelName, 'gemini-3.8-flash')
  assert.equal(resolved.variant, 'minimal')
  assert.equal(resolved.provider.name, 'google')

  // 2. OpenAI 未配置应被拦截，且错误消息不含敏感凭证
  await assert.rejects(
    () => resolveRealModel(fakeCtx, REAL_MODEL_DEFINITIONS[1]),
    (err) => {
      assert.ok(err.message.includes('openai is not configured'))
      return true
    },
  )

  // 3. MiniMax 未在 mock catalog 中出现应被拦截
  await assert.rejects(
    () => requireSharedRealModel(fakeCtx),
    (err) => {
      assert.ok(err.message.includes('provider minimax-anthropic not found in catalog'))
      return true
    },
  )
})

test('assertProviderUsageAlgebra 按当前 ModelUsage 语义校验四大厂商代数，reasoning 计入 output 且不重复计数', () => {
  // 测试意图：验证当前 ModelUsage 中 outputTokens 已包含 reasoning，providerTotalTokens 只累加一次；
  // Anthropic 支持可选 thinking（reasoningTokens 非 null <= outputTokens）或缺省 null，total 必须保留 null；
  // Gemini 原生 total 独立不强等式；TTL 拆分包仅解释 cacheWriteTokens，不额外计数。

  // 1. Google Gemini：output 已含 reasoning；不支持缓存写入；原生 totalTokenCount 独立（可能含 hosted 工具附加），不强等式约束。
  const validGemini = {
    inputTokens: 100,
    outputTokens: 60, // 含 reasoning 30
    cacheReadTokens: 50,
    cacheWriteTokens: 0,
    reasoningTokens: 30,
    providerTotalTokens: 210, // 独立原生 total
  }
  assert.doesNotThrow(() => assertProviderUsageAlgebra(validGemini, 'google'))
  assert.doesNotThrow(() => assertAssistantUsage(validGemini, { providerType: 'google' }))
  // 独立 total：原生 totalTokenCount 独立于分类之和（例如附加 hosted 工具调用消耗或服务端开销）
  assert.doesNotThrow(
    () => assertProviderUsageAlgebra({ ...validGemini, providerTotalTokens: 240 }, 'google'),
  )
  assert.doesNotThrow(
    () => assertProviderUsageAlgebra({ ...validGemini, providerTotalTokens: 209 }, 'google'),
  )
  assert.doesNotThrow(
    () => assertProviderUsageAlgebra({ ...validGemini, providerTotalTokens: null }, 'google'),
  )
  // 违规：Gemini 不支持 cacheWriteTokens
  assert.throws(
    () => assertProviderUsageAlgebra({ ...validGemini, cacheWriteTokens: 5 }, 'google'),
    /cacheWriteTokens must be 0/,
  )
  // 违规：reasoningTokens 超出 outputTokens
  assert.throws(
    () => assertProviderUsageAlgebra({ ...validGemini, reasoningTokens: 61 }, 'google'),
    /reasoningTokens must not exceed outputTokens/,
  )

  // 2. OpenAI Responses：total = input + cacheRead + cacheWrite + output。
  const validOpenAi = {
    inputTokens: 80,
    outputTokens: 35, // 含 reasoning 15
    cacheReadTokens: 20,
    cacheWriteTokens: 10,
    reasoningTokens: 15,
    providerTotalTokens: 145, // (80 + 20 + 10) + 35
  }
  assert.doesNotThrow(() => assertProviderUsageAlgebra(validOpenAi, 'openai_responses'))
  assert.doesNotThrow(() => assertAssistantUsage(validOpenAi, { providerType: 'openai_responses' }))
  // 违规：把 reasoning 再加一次（110 + 35 + 15 = 160）或任意算术不平
  assert.throws(
    () => assertProviderUsageAlgebra({ ...validOpenAi, providerTotalTokens: 160 }, 'openai_responses'),
    /OpenAI Responses providerTotalTokens algebra mismatch/,
  )
  assert.throws(
    () => assertProviderUsageAlgebra({ ...validOpenAi, providerTotalTokens: 144 }, 'openai_responses'),
    /OpenAI Responses providerTotalTokens algebra mismatch/,
  )
  // 未报告 total 时保留 null，不合成。
  assert.doesNotThrow(() =>
    assertProviderUsageAlgebra({ ...validOpenAi, providerTotalTokens: null }, 'openai_responses'),
  )

  // 3. Anthropic：outputTokens 包含 thinking（输出含 thinking 一次）；reasoningTokens 可选（未报告为 null，有 thinking 时非 null <= outputTokens）；total 未报告保持 null。
  const validAnthropic = {
    inputTokens: 100,
    outputTokens: 50,
    cacheReadTokens: 25,
    cacheWriteTokens: 15,
    cacheWriteByTtl: { 300: 10, 3600: 5 },
    reasoningTokens: null,
    providerTotalTokens: null,
  }
  assert.doesNotThrow(() => assertProviderUsageAlgebra(validAnthropic, 'anthropic'))
  assert.doesNotThrow(() => assertAssistantUsage(validAnthropic, { providerType: 'anthropic' }))
  // 官方支持可选 output_tokens_details.thinking_tokens（输出含 thinking 一次，reasoningTokens 非 null 且 <= outputTokens）
  assert.doesNotThrow(
    () => assertProviderUsageAlgebra({ ...validAnthropic, reasoningTokens: 0 }, 'anthropic'),
  )
  assert.doesNotThrow(
    () => assertProviderUsageAlgebra({ ...validAnthropic, reasoningTokens: 20 }, 'anthropic'),
  )
  assert.doesNotThrow(
    () => assertAssistantUsage({ ...validAnthropic, reasoningTokens: 20 }, { providerType: 'anthropic' }),
  )
  // 违规：reasoningTokens 超出 outputTokens
  assert.throws(
    () => assertProviderUsageAlgebra({ ...validAnthropic, reasoningTokens: 51 }, 'anthropic'),
    /reasoningTokens must not exceed outputTokens/,
  )
  // 违规：Anthropic providerTotal 不报告，任何非 null 值均非法。
  assert.throws(
    () => assertProviderUsageAlgebra({ ...validAnthropic, providerTotalTokens: 0 }, 'anthropic'),
    /Anthropic providerTotalTokens must be null/,
  )
  assert.throws(
    () => assertProviderUsageAlgebra({ ...validAnthropic, providerTotalTokens: 200 }, 'anthropic'),
    /Anthropic providerTotalTokens must be null/,
  )
  // 违规：TTL 拆分必须守恒到 cacheWriteTokens。
  assert.throws(
    () => assertProviderUsageAlgebra({ ...validAnthropic, cacheWriteByTtl: { 300: 14 } }, 'anthropic'),
    /cacheWriteByTtl must sum to cacheWriteTokens/,
  )

  // 4. DeepSeek (OpenAI Chat)：total = input + cacheRead + output（output 已含 reasoning）。
  const validDeepSeek = {
    inputTokens: 100,
    outputTokens: 60, // 含 reasoning 40
    cacheReadTokens: 30,
    cacheWriteTokens: 0,
    reasoningTokens: 40,
    providerTotalTokens: 190, // (100 + 30) + 60
  }
  assert.doesNotThrow(() => assertProviderUsageAlgebra(validDeepSeek, 'openai'))
  assert.doesNotThrow(() => assertAssistantUsage(validDeepSeek, { providerType: 'openai' }))
  // Chat adapter 同样支持缓存写入，必须计入 prompt 一次。
  assert.doesNotThrow(
    () => assertProviderUsageAlgebra(
      { ...validDeepSeek, cacheWriteTokens: 10, cacheWriteByTtl: { 300: 10 }, providerTotalTokens: 200 },
      'openai',
    ),
  )
  // 违规：把 reasoning 再加一次（130 + 60 + 40 = 230）或任意算术不平
  assert.throws(
    () => assertProviderUsageAlgebra({ ...validDeepSeek, providerTotalTokens: 230 }, 'openai'),
    /DeepSeek providerTotalTokens algebra mismatch/,
  )
  assert.throws(
    () => assertProviderUsageAlgebra({ ...validDeepSeek, providerTotalTokens: 189 }, 'openai'),
    /DeepSeek providerTotalTokens algebra mismatch/,
  )
})

test('assertProviderUsageAlgebra 区分已知零 total 与未报告', () => {
  // 非零分类配零 total 必须失败；全零及未报告则分别保留真实零与未知，不借旧零哨兵跳过校验。
  const usage = {
    inputTokens: 1,
    outputTokens: 0,
    cacheReadTokens: 0,
    cacheWriteTokens: 0,
    reasoningTokens: null,
    providerTotalTokens: 1,
  }
  for (const [providerType, expectedMessage] of [
    ['openai_responses', 'OpenAI Responses providerTotalTokens algebra mismatch: expected wireInput(1) + wireOutput(0) = 1, got 0'],
    ['openai', 'DeepSeek providerTotalTokens algebra mismatch: expected wirePrompt(1) + wireCompletion(0) = 1, got 0'],
  ]) {
    assert.doesNotThrow(() => assertProviderUsageAlgebra(usage, providerType))
    assert.doesNotThrow(() => assertProviderUsageAlgebra({ ...usage, providerTotalTokens: null }, providerType))
    assert.doesNotThrow(() => assertProviderUsageAlgebra({ ...usage, inputTokens: 0, providerTotalTokens: 0 }, providerType))
    assert.throws(
      () => assertProviderUsageAlgebra({ ...usage, providerTotalTokens: 0 }, providerType),
      { message: expectedMessage },
    )
  }
})

test('sanitizeArtifact 与 safeDiagnosticJson 递归严格脱敏推理文本、回放载荷与敏感元数据', () => {
  // 测试意图：确保 Anthropic thinking/redacted data/signature、OpenAI Responses reasoning summary/encrypted_content、OpenAI Chat reasoning_content/details、Gemini thought 兄弟 text/thoughtSignature、replay payload/raw usage/URL/credential/HTTP body 等任何敏感信息均无法在 sanitizeArtifact 与 safeDiagnosticJson 的序列化输出中存活，同时保留必要结构性长度与类型元数据。
  const sensitiveSource = {
    threadId: '00000000-0000-0000-0000-000000000001',
    status: 'IDLE',
    // 凭据与密钥
    apiKey: 'sk-abcdef1234567890',
    secretKey: 'top-secret-val',
    password: 'super-secret-password',
    authorization: 'Bearer super-secret-bearer-token',
    gatewayToken: 'gateway-secret-token',
    daemonToken: 'daemon-secret-token',
    auth: { raw: 'nested-secret-auth' },
    diagnostic: 'TEST_OPENAI_API_KEY=sensitive-key TEST_MINIMAX_API_KEY=another-key Bearer test-bearer-val',
    // URL
    url: 'https://api.openai.com/v1/chat/completions',
    baseUrl: 'https://api.minimaxi.chat/v1',
    endpointUrl: 'http://localhost:8080/api/v1',
    endpoint: 'https://generativelanguage.googleapis.com',
    message: 'Check download at https://example.com/blob/123 and http://internal.corp/data for detail',
    // Anthropic thinking block & redacted thinking & signature
    anthropicThinking: {
      type: 'thinking',
      thinking: 'secret thinking contents from Anthropic Claude model',
      signature: 'anthropic-signature-123456',
    },
    anthropicRedacted: {
      type: 'redacted_thinking',
      data: 'encrypted-thinking-data-789012',
    },
    anthropicThinkingWithText: {
      type: 'thinking',
      text: 'thinking in text field',
      signature: 'anthropic-sig-2',
    },
    // OpenAI Responses reasoning block, summary_text, encrypted_content
    responsesReasoning: {
      type: 'reasoning',
      summary_text: 'OpenAI Responses reasoning summary text',
      encrypted_content: 'responses-encrypted-content-abcdef',
      id: 'rs_12345',
    },
    responsesSummaryBlock: {
      type: 'summary_text',
      text: 'standalone Responses summary block text',
    },
    encryptedReasoningStandalone: 'encrypted-reasoning-standalone-val',
    summaryTextStandalone: 'summary-text-standalone-val',
    summary: 'summary-standalone-val',
    // OpenAI Chat reasoning_content, reasoning_details
    reasoning_content: 'DeepSeek chat reasoning content text',
    reasoning_details: [
      { step: 'detailed reasoning step 1' },
      { step: 'detailed reasoning step 2' },
    ],
    // Gemini thought part with thought: true (禁止残留兄弟 text 与 thoughtSignature)
    geminiPart: {
      thought: true,
      text: 'Gemini internal thinking process that must be stripped completely',
      thoughtSignature: 'gemini-signature-987654',
    },
    thoughtSignatureStandalone: 'gemini-signature-standalone-333',
    // providerBlockData, replayPayload, raw usage, HTTP bodies
    providerBlockData: { cursor: 'secret-cursor', messages: ['secret message'] },
    replayPayload: { payloadData: 'secret-replay-payload-leak' },
    rawUsageJson: '{"prompt_tokens":100,"completion_tokens":50}',
    rawUsageSnippet: '{"usage":{"total":150,"raw_usage_leak":true}}',
    httpBody: '{"stream":true,"prompt":"sensitive-http-body-leak"}',
    requestBody: '{"secret":"request-body-leak"}',
    responseBody: '{"secret":"response-body-leak"}',
    payload: '{"apiKey":"sk-nested-payload-secret","replayPayload":{"bad":"nested-replay-leak"},"url":"https://nested.url.com/api"}',
    // 安全字段（应保留）
    inputTokens: 100,
    outputTokens: 50,
    reasoningTokens: 25,
    providerTotalTokens: 175,
  }

  const cleaned = sanitizeArtifact(sensitiveSource)
  const sanitizedJson = JSON.stringify(cleaned)
  const diagnosticJson = safeDiagnosticJson(sensitiveSource)

  // 1. 验证两者输出中绝对不存在任何敏感明文
  const sensitiveStrings = [
    'sk-abcdef1234567890',
    'top-secret-val',
    'super-secret-password',
    'super-secret-bearer-token',
    'gateway-secret-token',
    'daemon-secret-token',
    'nested-secret-auth',
    'sensitive-key',
    'another-key',
    'test-bearer-val',
    'https://api.openai.com',
    'https://api.minimaxi.chat',
    'http://localhost:8080',
    'https://generativelanguage.googleapis.com',
    'https://example.com',
    'http://internal.corp',
    'secret thinking contents from Anthropic Claude model',
    'anthropic-signature-123456',
    'encrypted-thinking-data-789012',
    'thinking in text field',
    'anthropic-sig-2',
    'OpenAI Responses reasoning summary text',
    'standalone Responses summary block text',
    'responses-encrypted-content-abcdef',
    'encrypted-reasoning-standalone-val',
    'summary-text-standalone-val',
    'summary-standalone-val',
    'DeepSeek chat reasoning content text',
    'detailed reasoning step 1',
    'detailed reasoning step 2',
    'Gemini internal thinking process that must be stripped completely',
    'gemini-signature-987654',
    'gemini-signature-standalone-333',
    'secret-cursor',
    'secret-replay-payload-leak',
    'prompt_tokens',
    'completion_tokens',
    'raw_usage_leak',
    'sensitive-http-body-leak',
    'request-body-leak',
    'response-body-leak',
    'sk-nested-payload-secret',
    'nested-replay-leak',
    'https://nested.url.com',
  ]

  for (const target of sensitiveStrings) {
    assert.equal(
      sanitizedJson.includes(target),
      false,
      `sanitizeArtifact leaked sensitive string: "${target}" in ${sanitizedJson}`,
    )
    assert.equal(
      diagnosticJson.includes(target),
      false,
      `safeDiagnosticJson leaked sensitive string: "${target}" in ${diagnosticJson}`,
    )
  }

  // 2. 验证结构性元数据保留
  assert.equal(cleaned.geminiPart.thought, true)
  assert.equal(cleaned.geminiPart.present, true)
  assert.equal(typeof cleaned.geminiPart.text, 'undefined')
  assert.equal(typeof cleaned.geminiPart.thoughtSignature, 'undefined')
  assert.equal(typeof cleaned.geminiPart.textLength, 'number')
  assert.ok(cleaned.geminiPart.textLength > 0)

  assert.equal(cleaned.anthropicThinking.type, 'thinking')
  assert.equal(cleaned.anthropicThinking.present, true)
  assert.equal(typeof cleaned.anthropicThinking.thinking, 'undefined')
  assert.equal(typeof cleaned.anthropicThinking.signature, 'undefined')
  assert.ok(cleaned.anthropicThinking.length > 0)

  assert.equal(cleaned.anthropicRedacted.type, 'redacted_thinking')
  assert.equal(cleaned.anthropicRedacted.present, true)
  assert.equal(typeof cleaned.anthropicRedacted.data, 'undefined')
  assert.ok(cleaned.anthropicRedacted.length > 0)

  assert.equal(cleaned.responsesReasoning.type, 'reasoning')
  assert.equal(cleaned.responsesReasoning.present, true)
  assert.equal(typeof cleaned.responsesReasoning.summary_text, 'undefined')
  assert.equal(typeof cleaned.responsesReasoning.encrypted_content, 'undefined')
  assert.equal(cleaned.responsesReasoning.id, 'rs_12345')
  assert.equal(cleaned.responsesSummaryBlock.type, 'summary_text')
  assert.equal(cleaned.responsesSummaryBlock.present, true)
  assert.equal(typeof cleaned.responsesSummaryBlock.text, 'undefined')
  assert.ok(cleaned.responsesSummaryBlock.length > 0)

  // 3. 安全 Token 与状态字段正常保留
  assert.equal(cleaned.inputTokens, 100)
  assert.equal(cleaned.outputTokens, 50)
  assert.equal(cleaned.reasoningTokens, 25)
  assert.equal(cleaned.providerTotalTokens, 175)
  assert.equal(cleaned.status, 'IDLE')
})

test('assertAssistantUsage 接受各协议未报告或已知的 providerTotalTokens 与生产 MiniMax 样本', () => {
  // 测试意图：未报告总量使用 null，已知总量与分类一致；两者在各 Provider 下均可放行，
  // 且生产 MiniMax 真实返回（Anthropic 协议、零写入、未报告 reasoning/total）被正常接受。
  const validSharedUsage = {
    inputTokens: 100,
    outputTokens: 50,
    cacheReadTokens: 20,
    cacheWriteTokens: 0,
    reasoningTokens: 20,
  }

  for (const providerType of ['openai_responses', 'openai', 'google']) {
    for (const total of [null, 170]) {
      assert.doesNotThrow(
        () =>
          assertAssistantUsage(
            { ...validSharedUsage, providerTotalTokens: total },
            { providerType, requirePositiveIO: true },
          ),
        `expected providerTotalTokens=${total} to be accepted for ${providerType}`,
      )
    }
  }

  // 生产 MiniMax 真实 fixture：Anthropic 协议、零缓存写入、未报告 reasoningTokens 与 providerTotalTokens
  assert.doesNotThrow(() =>
    assertAssistantUsage(
      {
        inputTokens: 391,
        outputTokens: 112,
        cacheReadTokens: 3584,
        cacheWriteTokens: 0,
        reasoningTokens: null,
        providerTotalTokens: null,
      },
      { providerType: 'anthropic', requirePositiveIO: true },
    ),
  )
})

test('task 完成结果只认 NOTIFICATION(kind=JOB_RESULT) 的 sourceThreadId/notificationId，拒绝 CUSTOM_MESSAGE、用户伪 XML 与 TASK_BUDGET', () => {
  const childThreadId = '22222222-2222-4222-8222-222222222222'
  const otherThreadId = '33333333-3333-4333-8333-333333333333'
  const notificationId = '44444444-4444-4444-8444-444444444444'
  const otherNotificationId = '55555555-5555-4555-8555-555555555555'
  const envelope = '<job_result kind="SUBAGENT" status="COMPLETED"><result>M</result></job_result>'
  const notification = (sourceThreadId, id) => ({
    entryId: 'e-notification',
    entryType: 'NOTIFICATION',
    payload: {
      notificationId: id, kind: 'JOB_RESULT', sourceThreadId,
      job: { jobId: id, kind: 'SUBAGENT', title: 'Check', status: 'COMPLETED', childThreadId: sourceThreadId, report: 'M' },
    },
  })
  const customMessage = (text) => ({
    entryId: 'e-custom',
    entryType: 'CUSTOM_MESSAGE',
    payload: {
      message: {
        role: 'USER',
        contents: [{ type: 'text', text: `<system-reminder>\n${text}\n</system-reminder>` }],
      },
    },
  })

  const first = notification(childThreadId, notificationId)
  const other = notification(otherThreadId, otherNotificationId)
  assert.deepEqual(subagentResults([]), [])
  assert.deepEqual(subagentResults([
    first, other, customMessage(envelope),
    { ...first, payload: { kind: 'TASK_BUDGET', used: 5, budget: 5 } },
    { ...first, payload: { ...first.payload, job: { ...first.payload.job, kind: 'SHELL' } } },
    { ...first, payload: { kind: 'JOB_RESULT', message: { role: 'USER', contents: [{ type: 'text', text: envelope }] } } },
  ]), [first.payload, other.payload])
  assert.throws(() => subagentResults([{ ...first, payload: { ...first.payload, message: {} } }]), /task notification/)
})

test('委派子 Thread 必须指回发起父且 ROOT payload 只有 settings', () => {
  // 测试意图：执行父子关系是不可变 Thread 事实（HarnessThreadDTO.parentThreadId），不物化进 ROOT
  // payload；只有同时钉住父关系与 ROOT 纯度，才能真正证明结果是同一执行树的产物，而不是同 Session
  // 里另一条线程或带 subagentContext 的残留。
  const parentThreadId = '11111111-1111-4111-8111-111111111111'
  const childThreadId = '22222222-2222-4222-8222-222222222222'
  const rootPayload = {
    settings: {
      agentId: '55555555-5555-4555-8555-555555555555',
      agentName: 'default-assistant',
      execution: {
        driver: 'builtin',
        settings: { modelId: '66666666-6666-4666-8666-666666666666', variant: 'v' },
        modelName: 'm',
      },
    },
  }
  const snapshot = (thread, payload) => ({
    thread,
    entries: [{ entryId: 'e-root', entryType: 'ROOT', payload }],
  })
  const childThread = (parentThreadId) => ({
    threadId: childThreadId,
    parentThreadId,
    sessionId: '33333333-3333-4333-8333-333333333333',
    headEntryId: '44444444-4444-4444-8444-444444444444',
    name: 'main',
    nextCommandSequence: '1',
    version: '0',
  })

  const facts = delegatedChildFacts(parentThreadId, snapshot(childThread(parentThreadId), rootPayload))
  assert.equal(facts.parentThreadId, parentThreadId)
  assert.equal(facts.rootSettings.agentName, 'default-assistant')

  // 父关系不符 / 根 Thread（null）都不是委派子线程。
  assert.throws(
    () => delegatedChildFacts(parentThreadId, snapshot(childThread(null), rootPayload)),
    /child thread parent/,
  )
  assert.throws(
    () => delegatedChildFacts(parentThreadId, snapshot(childThread(childThreadId), rootPayload)),
    /child thread parent/,
  )
  // 带 subagentContext 的 ROOT 必须让断言失败，而不是被静默接受。
  assert.throws(
    () =>
      delegatedChildFacts(
        parentThreadId,
        snapshot(
          childThread(parentThreadId),
          { ...rootPayload, subagentContext: {} },
        ),
      ),
    /child ROOT payload fields must be/,
  )
})

test('task 异步接受结果 detailsJson、恰好一条 JOB_RESULT 与自动续跑只读真实 entry payload', () => {
  // 测试意图：失败时 artifacts 必须能区分「模型没调用 task」与「产品没记录结果/回合报错」，
  // 因此摘要要投影 role/tool 名/assistant 错误码；异步 task 接受结果只认 tool_result.detailsJson 的当前契约，
  // 完成通知只认 JOB_RESULT，且自动续跑必须读取通知之后的 assistant 消息。
  const jobId = '12345678-1234-1234-1234-123456789abc'
  const threadId = '22345678-1234-1234-1234-123456789abc'
  const details = {
    kind: 'job.started',
    jobId,
    threadId,
    title: 'child-agent task',
    jobKind: 'SUBAGENT',
  }
  const completion = {
    entryId: 'e-completion',
    entryType: 'NOTIFICATION',
    payload: {
      notificationId: '32345678-1234-1234-1234-123456789abc',
      kind: 'JOB_RESULT',
      sourceThreadId: threadId,
      job: { jobId, kind: 'SUBAGENT', title: details.title, status: 'COMPLETED', childThreadId: threadId,
        agent: 'child-agent', report: 'SUBAGENT-E2E-marker' },
    },
  }
  const entries = [
    {
      entryId: 'e1',
      entryType: 'ASSISTANT_ERROR',
      payload: { error: { code: 'MODEL_CALL_FAILED', message: 'boom' }, attempt: null },
    },
    {
      entryId: 'e2',
      entryType: 'MESSAGE',
      payload: {
        message: {
          role: 'TOOL',
          contents: [
            {
              type: 'tool_result',
              toolName: 'task',
              rendererKey: 'task',
              error: false,
              detailsJson: JSON.stringify(details),
              contents: [
                {
                  type: 'text',
                  text: `Task started. Job ID: ${jobId}. thread_id: ${threadId}. Results will be delivered automatically. Do not poll.`,
                },
              ],
            },
          ],
        },
      },
    },
    { entryId: 'e3', entryType: 'TURN_END', payload: { outcome: 'COMPLETED', continueModel: false } },
    completion,
    {
      entryId: 'e4',
      entryType: 'MESSAGE',
      payload: {
        message: {
          role: 'ASSISTANT',
          contents: [{ type: 'text', text: 'SUBAGENT-E2E-marker' }],
        },
      },
    },
  ]

  const results = collectTaskToolResults(entries)
  assert.equal(results.length, 1)
  assert.equal(results[0].rendererKey, 'task')
  assert.deepEqual(taskResultDetails(results[0]), details)
  for (const invalid of [
    { ...results[0], detailsJson: undefined },
    { ...results[0], detailsJson: 'not-json' },
    { ...results[0], detailsJson: JSON.stringify({ ...details, kind: 'other' }) },
    { ...results[0], detailsJson: JSON.stringify({ ...details, jobId: 'not-a-uuid' }) },
    { ...results[0], detailsJson: JSON.stringify({ ...details, threadId: 'not-a-uuid' }) },
    { ...results[0], detailsJson: JSON.stringify({ ...details, title: '' }) },
    { ...results[0], detailsJson: JSON.stringify({ ...details, jobKind: 'SHELL' }) },
    { ...results[0], detailsJson: JSON.stringify({ ...details, agent: 'extra' }) },
  ]) {
    assert.throws(() => taskResultDetails(invalid), /task result|canonical/)
  }
  const completions = subagentResults(entries)
  assert.equal(completions.length, 1)
  assert.equal(completions[0].sourceThreadId, threadId)
  assert.equal(subagentResumedAnswer(entries)?.payload?.message?.contents?.[0]?.text, 'SUBAGENT-E2E-marker')
  assert.equal(subagentResumedAnswer(entries.slice(0, 4)), null)

  const summary = summarizeThreadHistory(entries)
  assert.deepEqual(
    summary.map((row) => row.entryType),
    ['ASSISTANT_ERROR', 'MESSAGE', 'TURN_END', 'NOTIFICATION', 'MESSAGE'],
  )
  assert.equal(summary[0].errorCode, 'MODEL_CALL_FAILED')
  assert.equal(summary[1].role, 'TOOL')
  assert.equal(summary[1].contents[0].toolName, 'task')
  assert.equal(summary[2].outcome, 'COMPLETED')
})

test('E2E_BUILTIN_MODEL 只接受已声明的四个 idSuffix，缺省为 minimax_anthropic，非法值拒绝', () => {
  // 测试意图：两个内建工具 real case 允许显式换用另一个已声明 provider/model，但必须显式、可枚举、
  // 非法值直接失败——绝不静默 fallback 到其它 provider 或改写 provider identity。
  const declaredIds = REAL_MODEL_DEFINITIONS.map((def) => def.idSuffix)
  assert.deepEqual(declaredIds, [
    'google_gemini',
    'openai_responses',
    'minimax_anthropic',
    'deepseek_chat',
  ])

  assert.equal(resolveBuiltinModelDef(null).idSuffix, DEFAULT_BUILTIN_MODEL_ID)
  assert.equal(resolveBuiltinModelDef('').idSuffix, DEFAULT_BUILTIN_MODEL_ID)
  assert.equal(DEFAULT_BUILTIN_MODEL_ID, 'minimax_anthropic')

  for (const def of REAL_MODEL_DEFINITIONS) {
    assert.equal(resolveBuiltinModelDef(def.idSuffix).providerName, def.providerName)
  }

  for (const invalid of ['google', 'gemini', 'minimax-anthropic', 'google_gemini ', 'openai', 'nope']) {
    assert.throws(
      () => resolveBuiltinModelDef(invalid),
      /E2E_BUILTIN_MODEL must be one of google_gemini, openai_responses, minimax_anthropic, deepseek_chat/,
      `invalid value must be rejected: ${invalid}`,
    )
  }
})

function reasoningMockCtx(correctAnswer) {
  const modelId = '00000000-0000-4000-8000-00000000a001'
  const envId = '00000000-0000-4000-8000-000000001001'
  const agentId = '00000000-0000-4000-8000-000000002001'
  const spaceId = '00000000-0000-4000-8000-000000003001'
  const sessionId = '00000000-0000-4000-8000-000000004001'
  const threadId = '00000000-0000-4000-8000-000000005001'
  const entryId = '00000000-0000-4000-8000-000000006001'
  const commandId = '00000000-0000-4000-8000-000000007001'
  let marker = null
  const usage = {
    inputTokens: 100,
    outputTokens: 60,
    cacheReadTokens: 0,
    cacheWriteTokens: 0,
    cacheWriteByTtl: null,
    reasoningTokens: null,
    providerTotalTokens: null,
  }
  const snapshot = () => ({
    thread: {
      threadId,
      sessionId,
      headEntryId: entryId,
      parentThreadId: null,
      rootThreadId: threadId,
      yoloEnabled: false,
      name: 'reasoning',
      nextCommandSequence: '2',
      version: '1',
      executionControl: 'RUNNABLE',
      status: 'IDLE',
    },
    activeAssistantOutput: null,
    queuedCommands: [],
    toolInvocations: [],
    entries: [{
      entryId,
      entryType: 'MESSAGE',
      payload: {
        message: {
          role: 'ASSISTANT',
          contents: [{ type: 'text', text: `${correctAnswer} ${marker ?? ''}` }],
        },
        assistantMetadata: { usage },
      },
    }],
  })
  const handle = async (method, requestPath, body) => {
    if (requestPath === '/api/platform/providers') {
      return { status: 200, json: [{ name: 'minimax-anthropic', providerType: 'anthropic', baseUrl: 'https://provider.invalid', credential: { configured: true } }] }
    }
    if (requestPath === '/api/platform/models') {
      return { status: 200, json: [{ id: modelId, name: 'MiniMax-M3', config: { variants: [{ id: 'off' }] } }] }
    }
    if (method === 'POST' && requestPath === '/api/platform/agents') {
      return { status: 200, json: { id: agentId, name: body.name, version: '0' } }
    }
    if (requestPath === '/api/platform/environments') {
      return { status: 200, json: [{ id: envId, name: 'env', ready: true, status: 'READY', statusExpiresAt: null }] }
    }
    if (method === 'POST' && requestPath.endsWith('/sessions')) {
      marker = body.contents[0].text.match(/REASON-\S+/)[0]
      return { status: 200, json: { sessionId, threadId, initialCommandId: commandId, treeVersion: '1' } }
    }
    if (requestPath === '/api/platform/agents') return { status: 200, json: [] }
    if (requestPath === '/api/chat-spaces') return { status: 200, json: [{ id: spaceId, version: '1', archivedAt: null }] }
    if (method === 'GET' && requestPath.includes('/tree')) return { status: 200, json: { treeVersion: '1', groups: [], sessions: [] } }
    if (method === 'GET' && requestPath.startsWith('/api/harness/threads/')) return { status: 200, json: snapshot() }
    return { status: 200, json: {} }
  }
  return {
    async call(method, requestPath, body) { return handle(method, requestPath, body) },
    async request(requestPath, { method = 'GET', body } = {}) { return handle(method, requestPath, body) },
    async createSpace() { return spaceId },
    writeArtifact() {},
  }
}

test('reasoning levels smoke verifies each variant reply has the correct answer', { timeout: 20_000 }, async () => {
  // A reply with the marker but the wrong arithmetic product must fail the level.
  const def = { ...MINIMAX_ANTHROPIC_M3, variant: 'off', variants: ['off'] }
  await runRealReasoningLevelsSmoke(reasoningMockCtx('899'), def)
  await assert.rejects(runRealReasoningLevelsSmoke(reasoningMockCtx('42'), def), /899/)
})
