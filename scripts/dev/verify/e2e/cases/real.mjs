import { rmSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import {
  assert,
  assertExactFields,
  canonicalId,
  expectHttpError,
  listResults,
  sleep,
  cid,
} from '../lib/http.mjs'
import {
  approveToolInvocation,
  archiveChatSpace,
  assertChatSpaceSessionPlacement,
  assertRootYoloEnabled,
  canonicalUuid,
  createChatSpaceSession,
  createChatSpaceBranch,
  deleteChatSpaceSession,
  getThread,
  getThreadSnapshot,
  listEnvironments,
  requireReadImageResource,
  snapshotEntries,
  stopThread,
  threadParentIdOf,
  submitTurn,
  waitForModelContentDeltaAfterEventSubscribed,
  waitForQuiescentAllowingTool,
  waitForQuiescentThread,
} from '../lib/harness.mjs'
import { uploadPng } from '../lib/image-attachment.mjs'
import { deleteAgentFixture } from '../lib/fixtures.mjs'
import { createCaseAdder, findCase } from '../lib/registry.mjs'
import {
  REAL_MODEL_DEFINITIONS,
  MINIMAX_ANTHROPIC_M3,
} from '../lib/real-models.mjs'

export const cases = []
const registerCase = createCaseAdder(cases)
const getCase = (id) => findCase(cases, id)

/** 最小确定性稳定前缀字节数（>= 16KiB = 16384 bytes）。 */
export const MIN_CACHE_PREFIX_BYTES = 16 * 1024

/**
 * 构造确定性稳定 prompt cache 前缀，确保 byteLength >= 16KiB。
 */
export function buildCachePrefix() {
  const paragraph =
    'Deterministic system prompt preamble for multi-turn prompt caching verification. '
    + 'The model assistant operates under structured evaluation with invariant system context across turns. '
    + 'Adhere to evaluation guidelines, preserve session continuity, and emit exact instruction markers when requested. '
    + 'Context padding line: [0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ].\n'
  const paragraphBytes = Buffer.byteLength(paragraph, 'utf8')
  const repeats = Math.ceil(MIN_CACHE_PREFIX_BYTES / paragraphBytes) + 2
  return paragraph.repeat(repeats)
}

/**
 * 构造包含稳定大前缀与严格 marker 约束的 System Prompt。
 */
export function buildTextCacheSystemPrompt() {
  const prefix = buildCachePrefix()
  const instruction =
    'Strict Instruction: When the user message provides a marker, you must reply with that exact marker text. '
    + 'Do not call tools, do not explain, and keep the output concise.'
  return `${prefix}\n${instruction}`
}

/**
 * 从 catalog API 严格解析 model/provider：
 * - 校验 provider name / providerType / configured (必须为 true) / baseUrl (非空 string)
 * - 校验 model variant (存在于 variants 列表)
 * - 错误信息仅展示公开 DTO，杜绝泄露 secret
 */
export async function resolveRealModel(ctx, modelDef) {
  const { json: providersJson } = await ctx.call(
    'GET',
    '/api/platform/providers',
  )
  const providers = listResults(providersJson)
  const provider = providers.find((candidate) => candidate.name === modelDef.providerName)
  assert(
    provider,
    `provider ${modelDef.providerName} not found in catalog: ${safeDiagnosticJson(providers.map((p) => p.name))}`,
  )
  assert(
    provider.providerType === modelDef.providerType,
    `provider ${modelDef.providerName} type mismatch: expected ${modelDef.providerType}, got ${provider.providerType}`,
  )
  assert(
    provider.credential?.configured === true,
    `provider ${modelDef.providerName} is not configured`,
  )
  assert(
    typeof provider.baseUrl === 'string' && provider.baseUrl.trim().length > 0,
    `provider ${modelDef.providerName} has empty or missing baseUrl`,
  )

  const { json: modelsJson } = await ctx.call(
    'GET',
    '/api/platform/models',
  )
  const models = listResults(modelsJson)
  const model = models.find((candidate) => candidate.name === modelDef.modelName)
  assert(
    model,
    `model ${modelDef.modelName} not found in catalog`,
  )
  const variants = model.config?.variants || []
  assert(
    Array.isArray(variants) && variants.some((v) => v.id === modelDef.variant),
    `model ${modelDef.modelName} does not declare variant ${modelDef.variant}: ${safeDiagnosticJson(variants)}`,
  )

  if (Array.isArray(modelDef.variants)) {
    const declaredVariantIds = variants.map((v) => v.id)
    assert(
      declaredVariantIds.length === modelDef.variants.length
        && declaredVariantIds.every((v, i) => v === modelDef.variants[i]),
      `model ${modelDef.modelName} variant contract mismatch: expected ${safeDiagnosticJson(modelDef.variants)}, got ${safeDiagnosticJson(declaredVariantIds)}`,
    )
  }

  return {
    providerName: modelDef.providerName,
    modelName: modelDef.modelName,
    variant: modelDef.variant,
    variants: modelDef.variants || [modelDef.variant],
    provider,
    model,
  }
}

/** Stop 与 branch 缺省使用 MiniMax，不受仅面向工具的环境变量影响。 */
export async function requireSharedRealModel(ctx) {
  return await resolveRealModel(ctx, ctx.realModel ?? MINIMAX_ANTHROPIC_M3)
}

/** 两个内建工具 real case 默认使用的已声明模型 id。 */
export const DEFAULT_BUILTIN_MODEL_ID = 'minimax_anthropic'

/**
 * 解析 `E2E_BUILTIN_MODEL`：只接受 {@link REAL_MODEL_DEFINITIONS} 已声明的 idSuffix（google_gemini /
 * openai_responses / minimax_anthropic / deepseek_chat），缺省为 {@link DEFAULT_BUILTIN_MODEL_ID}。
 *
 * <p>该选项只让 `real.task_delegation` 与 `tool.read_turn` 换用另一个**已声明**的 provider/model 跑同一套
 * 内建工具验收，绝不自动 fallback、不改 provider identity、也不替代各 provider 专项 case。
 */
export function resolveBuiltinModelDef(value = process.env.E2E_BUILTIN_MODEL) {
  const idSuffix = value == null || value === '' ? DEFAULT_BUILTIN_MODEL_ID : String(value)
  const def = REAL_MODEL_DEFINITIONS.find((candidate) => candidate.idSuffix === idSuffix)
  if (!def) {
    throw new Error(
      `E2E_BUILTIN_MODEL must be one of ${REAL_MODEL_DEFINITIONS.map((d) => d.idSuffix).join(', ')}`
        + `; got ${JSON.stringify(value)}`,
    )
  }
  return def
}

/** 两个内建工具 real case 优先使用本次选择，否则读取 E2E_BUILTIN_MODEL。 */
export async function requireBuiltinModel(ctx) {
  const def = ctx.realModel ?? resolveBuiltinModelDef()
  const resolved = await resolveRealModel(ctx, def)
  return { ...resolved, idSuffix: def.idSuffix, title: def.title }
}

/** 报告 artifact 用的实际 provider/model 选择。 */
function builtinModelChoice(model) {
  return {
    idSuffix: model.idSuffix,
    providerName: model.providerName,
    modelName: model.modelName,
    variant: model.variant,
  }
}

/**
 * 针对当前运行时 ModelUsage 各归一化字段校验厂商特定用量代数。
 *
 * 各字段含义（依据当前各 Java StreamAccumulator 实现）：
 * - inputTokens: 互斥扣除 cached / cacheWrite 后的普通输入 token
 * - outputTokens: 包含 reasoning 的输出总量
 * - cacheReadTokens: 命中的提示缓存 token
 * - cacheWriteTokens: 缓存写入总量，cacheWriteByTtl 仅是其 TTL 秒数拆分
 * - reasoningTokens: 输出总量的子集，未报告时为 null
 * - providerTotalTokens: 厂商原始总量，未报告时为 null，不合成
 */
export function assertProviderUsageAlgebra(usage, providerType, { modelName } = {}) {
  assertUsageShape(usage)

  const {
    inputTokens,
    outputTokens,
    cacheReadTokens,
    cacheWriteTokens,
    reasoningTokens,
    providerTotalTokens,
  } = usage

  switch (providerType) {
    case 'google': {
      // Gemini 协议：
      // wire prompt = inputTokens + cacheReadTokens
      // outputTokens 已包含 wire candidates + thoughts；不支持缓存写入。
      assert(cacheWriteTokens === 0, `Gemini cacheWriteTokens must be 0, got: ${cacheWriteTokens}`)

      // Gemini 原生 totalTokenCount 独立（可能包含 hosted 工具等服务端附加），不能强等式绑定；
      // 保留上游原始报告验证，不从分类伪造 total。
      break
    }

    case 'openai_responses': {
      // OpenAI Responses 协议：
      // rawInputTokens = inputTokens + cacheReadTokens + cacheWriteTokens
      // rawOutputTokens = outputTokens（已含 reasoning）

      const wireInput = inputTokens + cacheReadTokens + cacheWriteTokens
      const wireOutput = outputTokens

      // providerTotal = rawInput + rawOutput = wireInput + wireOutput
      if (providerTotalTokens !== null) {
        const expectedTotal = wireInput + wireOutput
        assert(
          providerTotalTokens === expectedTotal,
          `OpenAI Responses providerTotalTokens algebra mismatch: expected wireInput(${wireInput}) + wireOutput(${wireOutput}) = ${expectedTotal}, got ${providerTotalTokens}`,
        )
      }
      break
    }

    case 'anthropic': {
      // Anthropic 协议：
      // outputTokens 已包含 wire output_tokens（含可选 thinking_tokens 一次，不重复相加）；
      // reasoningTokens 来自 output_tokens_details.thinking_tokens，可选（未报告时为 null，有 thinking 时 <= outputTokens）；
      // Wire 未报告 total_tokens；保留 null，不合成总量。
      assert(
        providerTotalTokens === null,
        `Anthropic providerTotalTokens must be null in normalized DTO, got: ${providerTotalTokens}`,
      )
      break
    }

    case 'openai': {
      // OpenAI Chat accumulator 也解析 cache_write_tokens/cache_creation_input_tokens。
      // promptTokens = inputTokens + cacheReadTokens + cacheWriteTokens
      // completionTokens = outputTokens（已含 reasoning）。

      const wirePrompt = inputTokens + cacheReadTokens + cacheWriteTokens
      const wireCompletion = outputTokens

      // providerTotal = wirePrompt + wireCompletion
      if (providerTotalTokens !== null) {
        const expectedTotal = wirePrompt + wireCompletion
        assert(
          providerTotalTokens === expectedTotal,
          `DeepSeek providerTotalTokens algebra mismatch: expected wirePrompt(${wirePrompt}) + wireCompletion(${wireCompletion}) = ${expectedTotal}, got ${providerTotalTokens}`,
        )
      }
      break
    }

    default:
      break
  }
}

/**
 * 安全格式化诊断用 JSON 字符串（递归脱敏后序列化）。
 */
export function safeDiagnosticJson(obj, indent = 2) {
  return JSON.stringify(sanitizeArtifact(obj), null, indent)
}

// 与 ModelUsage 一致：四个互斥分类，两个 nullable 原始报告，TTL 拆分不额外计数。
function assertUsageShape(usage) {
  assert(usage && typeof usage === 'object' && !Array.isArray(usage), 'usage must be an object')
  const count = (value, field) => assert(
    Number.isSafeInteger(value) && value >= 0,
    `usage.${field} must be a non-negative safe integer`,
  )
  for (const field of ['inputTokens', 'outputTokens', 'cacheReadTokens', 'cacheWriteTokens']) {
    count(usage[field], field)
  }
  for (const field of ['reasoningTokens', 'providerTotalTokens']) {
    if (usage[field] !== null) {
      count(usage[field], field)
    }
  }
  assert(
    usage.reasoningTokens === null || usage.reasoningTokens <= usage.outputTokens,
    'reasoningTokens must not exceed outputTokens',
  )
  const ttl = usage.cacheWriteByTtl
  if (ttl !== undefined && ttl !== null) {
    assert(typeof ttl === 'object' && !Array.isArray(ttl), 'cacheWriteByTtl must be an object')
    let sum = 0
    for (const [seconds, tokens] of Object.entries(ttl)) {
      assert(/^[1-9]\d*$/.test(seconds) && Number.isSafeInteger(Number(seconds)),
        'cacheWriteByTtl keys must be canonical positive seconds')
      count(tokens, `cacheWriteByTtl.${seconds}`)
      sum += tokens
      assert(Number.isSafeInteger(sum), 'cacheWriteByTtl sum must be a safe integer')
    }
    // 空拆分表示未知 TTL；非空拆分必须守恒。
    if (Object.keys(ttl).length > 0) {
      assert(sum === usage.cacheWriteTokens, 'cacheWriteByTtl must sum to cacheWriteTokens')
    }
  }
}

/** 校验当前 ModelUsage schema；需要真实 IO 时使用分类输入和已含 reasoning 的输出总量。 */
export function assertAssistantUsage(
  usage,
  { requirePositiveIO = true, providerType, modelName } = {},
) {
  assertUsageShape(usage)

  if (requirePositiveIO) {
    assert(
      usage.inputTokens + usage.cacheReadTokens + usage.cacheWriteTokens > 0,
      `categorized inputTokens must be > 0: ${safeDiagnosticJson(usage)}`,
    )
    assert(usage.outputTokens > 0, `outputTokens must be > 0: ${safeDiagnosticJson(usage)}`)
  }

  if (providerType) {
    assertProviderUsageAlgebra(usage, providerType, { modelName })
  }
}

/**
 * 脱敏写入 artifact 的数据：过滤所有凭证、密钥、base URL、原始 usage JSON、replay payload、thinking 全文与 HTTP bodies。
 */
export function sanitizeArtifact(data) {
  if (data === null || data === undefined) return data
  if (typeof data === 'string') {
    const trimmed = data.trim()
    if (
      (trimmed.startsWith('{') && trimmed.endsWith('}'))
      || (trimmed.startsWith('[') && trimmed.endsWith(']'))
    ) {
      try {
        const parsed = JSON.parse(data)
        if (parsed && typeof parsed === 'object') {
          return JSON.stringify(sanitizeArtifact(parsed))
        }
      } catch {
        // 非合法 JSON，回退至纯文本脱敏
      }
    }
    let sanitized = data
      .replace(/https?:\/\/[^\s"'`<>{}]+/gi, '[REDACTED_URL]')
      .replace(/\bBearer\s+[^\s"',]+/gi, 'Bearer [REDACTED]')
      .replace(/\b(?:sk|key|token)-[A-Za-z0-9_-]{8,}\b/gi, '[REDACTED]')
      .replace(
        /\b(TEST_[A-Z0-9_]*(?:API_KEY|BASE_URL)|apiKey|credential|authorization|secret|password)=([^\s&"']+)/gi,
        '$1=[REDACTED]',
      )
    if (sanitized.length > 200) {
      sanitized = `${sanitized.slice(0, 160)}...[TRUNCATED]`
    }
    return sanitized
  }
  if (Array.isArray(data)) {
    return data.map((item) => sanitizeArtifact(item))
  }
  if (typeof data === 'object') {
    // 1. Gemini part with thought: true (禁止残留兄弟 text 与 thoughtSignature)
    if (data.thought === true) {
      return {
        thought: true,
        present: true,
        textLength: typeof data.text === 'string' ? data.text.length : 0,
      }
    }

    // 2. Anthropic thinking / redacted_thinking block (禁止残留 thinking 文本、签名或加密 data)
    if (data.type === 'thinking' || data.type === 'redacted_thinking') {
      const length =
        typeof data.text === 'string'
          ? data.text.length
          : typeof data.thinking === 'string'
            ? data.thinking.length
            : typeof data.data === 'string'
              ? data.data.length
              : 0
      return {
        type: data.type,
        present: true,
        length,
      }
    }

    // 3. OpenAI Responses reasoning block (type: 'reasoning')
    if (data.type === 'reasoning') {
      return {
        type: 'reasoning',
        present: true,
        ...(data.id ? { id: data.id } : {}),
      }
    }
    if (data.type === 'summary_text') {
      return {
        type: 'summary_text',
        present: true,
        length: typeof data.text === 'string' ? data.text.length : 0,
      }
    }

    const result = {}
    for (const [key, value] of Object.entries(data)) {
      const lower = key.toLowerCase()
      if (
        lower.includes('key')
        || lower.includes('secret')
        || lower.includes('password')
        || lower.includes('credential')
        || lower.includes('authorization')
        || lower.includes('baseurl')
        || lower.includes('base_url')
        || lower === 'auth'
        || (lower.includes('token') && !lower.includes('tokens'))
      ) {
        result[key] = '[REDACTED]'
      } else if (
        lower === 'url'
        || lower === 'endpoint'
        || lower === 'endpointurl'
        || lower === 'endpoint_url'
        || lower.includes('url')
      ) {
        result[key] = '[REDACTED_URL]'
      } else if (
        lower.includes('rawusage')
        || lower.includes('raw_usage')
      ) {
        result[key] = '[REDACTED_RAW_USAGE]'
      } else if (
        lower.includes('providerblockdata')
        || lower.includes('provider_block_data')
        || lower.includes('replaypayload')
        || lower.includes('replay_payload')
        || lower === 'payload'
        || lower === 'payloadjson'
        || lower === 'payload_json'
      ) {
        result[key] = '[REDACTED_REPLAY_PAYLOAD]'
      } else if (
        lower === 'thoughttokens'
        || lower === 'thought_tokens'
        || lower === 'reasoningtokens'
        || lower === 'reasoning_tokens'
      ) {
        result[key] = value
      } else if (
        lower.includes('thoughtsignature')
        || lower.includes('thought_signature')
        || lower === 'signature'
        || lower === 'signatures'
      ) {
        result[key] = '[REDACTED_SIGNATURE]'
      } else if (
        lower.includes('encryptedreasoning')
        || lower.includes('encrypted_reasoning')
        || lower.includes('encryptedcontent')
        || lower.includes('encrypted_content')
      ) {
        result[key] = '[REDACTED_ENCRYPTED_CONTENT]'
      } else if (
        lower.includes('summarytext')
        || lower.includes('summary_text')
        || lower === 'summary'
      ) {
        result[key] = '[REDACTED_SUMMARY]'
      } else if (
        lower.includes('reasoningcontent')
        || lower.includes('reasoning_content')
        || lower.includes('reasoningdetails')
        || lower.includes('reasoning_details')
      ) {
        result[key] = '[REDACTED_REASONING_CONTENT]'
      } else if (lower === 'thinking' || lower === 'thought' || lower === 'thoughts') {
        result[key] =
          typeof value === 'string'
            ? { present: true, length: value.length }
            : '[REDACTED_THINKING]'
      } else if (
        lower.includes('httpbody')
        || lower.includes('http_body')
        || lower === 'body'
        || lower.includes('requestbody')
        || lower.includes('request_body')
        || lower.includes('responsebody')
        || lower.includes('response_body')
      ) {
        result[key] = '[REDACTED_HTTP_BODY]'
      } else {
        result[key] = sanitizeArtifact(value)
      }
    }
    return result
  }
  return data
}

async function cleanupChatSpaceSession(ctx, spaceId, sessionId) {
  if (!spaceId) return
  try {
    if (sessionId) await deleteChatSpaceSession(ctx, spaceId, sessionId)
  } catch {
    // Best-effort cleanup must not replace the case result.
  }
  await archiveChatSpace(ctx, spaceId).catch(() => undefined)
}

function realWorkspaceRoot() {
  const root = process.env.DAEMON_ENV_ROOT
  assert(root && path.isAbsolute(root), 'E2E requires an absolute DAEMON_ENV_ROOT from lib.sh')
  return root
}

async function createRealChatSpaceSession(ctx, title, agent, message, { environmentId = null } = {}) {
  const environments = await listEnvironments(ctx)
  const environment = environments.find((candidate) => candidate.id === environmentId)
    ?? environments.find((candidate) => candidate.status === 'READY')
  assert(environment, 'ChatSpace session creation requires a READY Environment')
  const space = { id: await ctx.createSpace(title) }
  try {
    const session = await createChatSpaceSession(ctx, space.id, {
      idempotencyKey: cid(),
      title,
      environmentId: environment.id,
      cwd: realWorkspaceRoot(),
      agentId: agent.id,
      contents: [{ type: 'TEXT', text: message }],
    })
    return { space, session }
  } catch (error) {
    await cleanupChatSpaceSession(ctx, space.id)
    throw error
  }
}

async function cleanupAgent(ctx, agent) {
  if (!agent?.name) return
  try {
    await deleteAgentFixture(ctx, agent.name)
  } catch {
    // 尽力 cleanup，保留主断言失败
  }
}

// ---------------------------------------------------------------------------
// 1. 四指定模型文本+缓存 case 注册 (L2, requires: ['real'])
// ---------------------------------------------------------------------------
// 每轮同时验证查询快照与对应 assistant 之后的 TURN_END，避免旧轮次完成掩盖新轮次失败。
function assertTextCacheRoundCompleted(snapshot, entries, assistant) {
  assert(snapshot.thread.status === 'IDLE', 'text cache snapshot thread must be IDLE')
  assert(snapshot.activeAssistantOutput === null, 'IDLE snapshot must expose no active model invocation')
  assert((snapshot.queuedCommands || []).length === 0, 'queued commands must be empty')
  const assistantIndex = entries.findIndex((entry) => entry.entryId === assistant.entryId)
  const turnEnd = entries.slice(assistantIndex + 1).find((entry) => entryType(entry) === 'TURN_END')
  const payload = parseEntryPayload(turnEnd)
  assert(
    payload.outcome === 'COMPLETED' && payload.continueModel === false,
    'expected corresponding COMPLETED TURN_END with continueModel false',
  )
}

for (const def of REAL_MODEL_DEFINITIONS) {
  registerCase({
    id: `real.text_cache.${def.idSuffix}`,
    modelIdSuffix: def.idSuffix,
    level: 'L2',
    title: `${def.title} 真实文本与缓存轮次`,
    requires: ['real'],
    docs: (
      def.providerType === 'google'
        ? `验证 ${def.modelName}（variant ${def.variant}）：创建临时无工具 Agent，system prompt 包含 >=16KiB 确定性前缀；首轮验证 durable TURN_START -> USER -> normal ASSISTANT -> TURN_END(COMPLETED)、IDLE、无 active invocation、usage 七字段合法且 input/output/providerTotal 事实有效；同 Thread 发 1 个短 follow-up，断言非空/marker 回复与 usage 并观测 cache hit（Google Gemini implicit cache 为服务端机会性能力，只观测 cache hit，确定性 cachedContentTokenCount 映射由 provider 单测覆盖），写脱敏 artifact`
        : `验证 ${def.modelName}（variant ${def.variant}）：创建临时无工具 Agent，system prompt 包含 >=16KiB 确定性前缀；首轮验证 durable TURN_START -> USER -> normal ASSISTANT -> TURN_END(COMPLETED)、IDLE、无 active invocation、usage 七字段合法且 input/output/providerTotal 事实有效；同 Thread 发 1~3 个短 follow-up，逐轮断言非空/marker 回复与 usage，最终要求至少一个 follow-up cacheReadTokens > 0，写脱敏 artifact`
    ) + '；每轮校验 IDLE、无 active activeAssistantOutput/queuedCommands、对应 TURN_END COMPLETED 且 continueModel false，逐轮写统一 rounds artifact；'
      + `须开启真模型（如 --real 或 --real-model），最多 ${def.providerType === 'google' ? 2 : 4} 次请求，不自动加重试，cachePolicy=${def.providerType === 'google' ? 'observed' : 'required'}。`,
    // 所有协议使用相同的逐轮证据结构；case PASS 与缓存观测结果分别表达。
    async run(ctx) {
      const resolved = await resolveRealModel(ctx, def)
      const suffix = cid().slice(0, 8)
      const systemPrompt = buildTextCacheSystemPrompt()
      let agent = null
      let space = null
      let sessionId = null
      try {
        const { json: agentJson } = await ctx.call('POST', '/api/platform/agents', {
          name: `e2e-cache-${def.idSuffix}-${suffix}`,
          description: `Temporary text cache agent for ${def.title}.`,
          driver: 'builtin',
          systemPrompt,
          defaultModelId: resolved.model.id,
          variant: resolved.variant,
          tools: [],
          skillIds: [],
          useProjectSkills: false,
          allowDelegation: false,
          subagentIds: [],
          launchArgs: [],
        })
        agent = agentJson
        const firstMarker = `MARKER-FIRST-${cid().slice(0, 8)}`
        const firstUserPrompt = `Echo exactly this marker: ${firstMarker}`
        const created = await createRealChatSpaceSession(
          ctx,
          `e2e-space-${def.idSuffix}-${suffix}`,
          agent,
          firstUserPrompt,
        )
        space = created.space
        sessionId = created.session.sessionId
        const threadId = created.session.threadId
        const evidence = {
          modelDef: {
            providerName: def.providerName,
            modelName: def.modelName,
            variant: def.variant,
            providerType: def.providerType,
          },
          threadId,
          cachePolicy: def.providerType === 'google' ? 'observed' : 'required',
          cacheOutcome: 'NOT_EVALUATED',
          // 已完成的单请求观测数，不是底层 transport retries 计数。
          modelRequestCount: 0,
          rounds: [],
        }
        const recordRound = (usage) => {
          // 显式 allowlist：不输出回复、raw provider config/URL/error 或额外 usage 属性。
          const {
            inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens,
            cacheWriteByTtl, reasoningTokens, providerTotalTokens,
          } = usage
          const inputTotal = inputTokens + cacheReadTokens + cacheWriteTokens
          evidence.rounds.push({
            ordinal: evidence.rounds.length + 1,
            usage: {
              inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens,
              cacheWriteByTtl, reasoningTokens, providerTotalTokens,
            },
            cacheReadRatio: inputTotal > 0 ? cacheReadTokens / inputTotal : 0,
          })
          evidence.modelRequestCount = evidence.rounds.length
          const followUps = evidence.rounds.slice(1)
          evidence.cacheOutcome = followUps.some((round) => round.usage.cacheReadTokens > 0)
            ? 'HIT' : followUps.length > 0 ? 'NOT_OBSERVED' : 'NOT_EVALUATED'
          ctx.writeArtifact(`real-text-cache-${def.idSuffix}.json`, JSON.stringify(evidence, null, 2))
        }

        const firstQuiescent = await waitForQuiescentThread(ctx, threadId, {
          timeoutMs: 180_000,
          intervalMs: 500,
        })
        assert(firstQuiescent.status === 'IDLE', `thread not IDLE: ${safeDiagnosticJson(firstQuiescent)}`)

        const firstSnapshot = await getThreadSnapshot(ctx, threadId)

        const firstEntries = firstSnapshot.entries || []
        const firstUserIndex = findUserEntryIndex(firstEntries, firstMarker)
        const firstTurnStartIndex = firstEntries.findIndex((entry) => entryType(entry) === 'TURN_START')
        const firstAssistants = normalAssistantEntries(firstEntries)
        assert(firstAssistants.length > 0, `no normal assistant entry found: ${safeDiagnosticJson(firstEntries)}`)
        const firstAssistantEntry = firstAssistants.at(-1)
        const firstAssistantIndex = firstEntries.findIndex(
          (entry) => String(entry.entryId) === String(firstAssistantEntry.entryId),
        )
        const firstTurnEndIndex = firstEntries.findIndex((entry) => entryType(entry) === 'TURN_END')

        assert(
          firstTurnStartIndex >= 0
            && firstUserIndex >= 0
            && firstTurnStartIndex < firstUserIndex
            && firstUserIndex < firstAssistantIndex
            && firstAssistantIndex < firstTurnEndIndex,
          `expected TURN_START -> USER -> normal ASSISTANT MESSAGE -> TURN_END(COMPLETED): ${safeDiagnosticJson(firstEntries)}`,
        )

        assertTextCacheRoundCompleted(firstSnapshot, firstEntries, firstAssistantEntry)

        const firstText = messageText(firstAssistantEntry)
        assert(
          firstText.trim().length > 0 && firstText.includes(firstMarker),
          `first assistant reply must contain marker ${firstMarker}: ${firstText}`,
        )

        const firstAssistantPayload = parseEntryPayload(firstAssistantEntry)
        const firstUsage = firstAssistantPayload.assistantMetadata?.usage
        assertAssistantUsage(firstUsage, {
          requirePositiveIO: true,
          providerType: def.providerType,
          modelName: def.modelName,
        })

        recordRound(firstUsage)
        let cacheHit = false
        const maxFollowUpRounds = def.providerType === 'google' ? 1 : 3
        for (let round = 1; round <= maxFollowUpRounds; round++) {
          const currentThread = await getThread(ctx, threadId)
          const followUpMarker = `MARKER-FOLLOWUP-${round}-${cid().slice(0, 8)}`
          const followUpPrompt = `Follow-up round ${round}. Echo exactly this marker: ${followUpMarker}`
          await submitTurn(ctx, threadId, {
            idempotencyKey: cid(),
            expectedHeadEntryId: currentThread.headEntryId,
            agentId: agent.id,
            contents: [{ type: 'TEXT', text: followUpPrompt }],
          })

          const quiescent = await waitForQuiescentThread(ctx, threadId, {
            timeoutMs: 180_000,
            intervalMs: 500,
          })
          assert(
            quiescent.status === 'IDLE',
            `thread not IDLE after follow-up round ${round}: ${safeDiagnosticJson(quiescent)}`,
          )

          const roundSnapshot = await getThreadSnapshot(ctx, threadId)
          const roundEntries = roundSnapshot.entries || []
          const roundUserIndex = findUserEntryIndex(roundEntries, followUpMarker)
          assert(
            roundUserIndex >= 0,
            `follow-up USER entry missing in round ${round}: ${safeDiagnosticJson(roundEntries)}`,
          )

          const entriesAfterUser = roundEntries.slice(roundUserIndex + 1)
          const roundAssistants = normalAssistantEntries(entriesAfterUser)
          assert(roundAssistants.length > 0, `no assistant entry after user in round ${round}`)
          const roundAssistant = roundAssistants.at(-1)
          assertTextCacheRoundCompleted(roundSnapshot, entriesAfterUser, roundAssistant)
          const roundText = messageText(roundAssistant)
          assert(
            roundText.trim().length > 0 && roundText.includes(followUpMarker),
            `follow-up round ${round} assistant reply must contain marker ${followUpMarker}: ${roundText}`,
          )

          const roundPayload = parseEntryPayload(roundAssistant)
          const usage = roundPayload.assistantMetadata?.usage
          assertAssistantUsage(usage, {
            requirePositiveIO: true,
            providerType: def.providerType,
            modelName: def.modelName,
          })

          recordRound(usage)

          if (usage.cacheReadTokens > 0) {
            cacheHit = true
            break
          }
        }

        if (def.providerType !== 'google') {
          assert(
            cacheHit,
            `expected at least one follow-up turn to have cacheReadTokens > 0 for ${def.title}. Usages: ${safeDiagnosticJson(evidence.rounds)}`,
          )
        }
      } finally {
        await cleanupChatSpaceSession(ctx, space?.id, sessionId)
        await cleanupAgent(ctx, agent)
      }
    },
  })
}

// ---------------------------------------------------------------------------
// 2. 四指定模型多推理级别烟雾测试 case 注册 (L2, requires: ['real'])
// ---------------------------------------------------------------------------

export async function runRealReasoningLevelsSmoke(ctx, def) {
  const resolved = await resolveRealModel(ctx, def)
  const variantsToTest = resolved.variants || [def.variant]
  const testedVariants = []

  for (const variant of variantsToTest) {
    let varAgent = null
    let varSpace = null
    let varSessionId = null
    try {
      const varSuffix = cid().slice(0, 8)
      const varMarker = `REASON-${def.idSuffix}-${variant}-${varSuffix}`
      const { json: varAgentJson } = await ctx.call('POST', '/api/platform/agents', {
        name: `e2e-reason-${def.idSuffix}-${variant}-${varSuffix}`,
        description: `Temporary reasoning agent for ${def.title} ${variant}.`,
        systemPrompt:
          'You are a precise reasoning assistant. Compute the answer carefully and reply with the required marker.',
        driver: 'builtin',
        defaultModelId: resolved.model.id,
        variant,
        tools: [],
        skillIds: [],
        useProjectSkills: false,
        allowDelegation: false,
        subagentIds: [],
        launchArgs: [],
      })
      varAgent = varAgentJson
      const varPrompt = `Calculate 29 * 31. State the final product clearly and append this marker: ${varMarker}`
      const created = await createRealChatSpaceSession(
        ctx,
        `e2e-reason-space-${def.idSuffix}-${variant}-${varSuffix}`,
        varAgent,
        varPrompt,
      )
      varSpace = created.space
      varSessionId = created.session.sessionId
      const varThreadId = created.session.threadId

      const varQuiescent = await waitForQuiescentThread(ctx, varThreadId, {
        timeoutMs: 180_000,
        intervalMs: 500,
      })
      assert(varQuiescent.status === 'IDLE', `thread not IDLE: ${safeDiagnosticJson(varQuiescent)}`)

      const varSnapshot = await getThreadSnapshot(ctx, varThreadId)
      const varEntries = varSnapshot.entries || []
      assert(
        !varEntries.some((entry) => entryType(entry) === 'ASSISTANT_ERROR'),
        `unexpected ASSISTANT_ERROR in variant ${variant}: ${safeDiagnosticJson(varEntries)}`,
      )

      const varAssistants = normalAssistantEntries(varEntries)
      assert(varAssistants.length > 0, `no assistant entry in variant ${variant}`)
      const varAssistant = varAssistants.at(-1)
      const varPayload = parseEntryPayload(varAssistant)
      const replyText = messageText(varAssistant)
      assert(replyText.includes('899') && replyText.includes(varMarker),
        `variant ${variant} reply must contain 899 and marker ${varMarker}: ${safeDiagnosticJson(replyText)}`)
      const varUsage = varPayload.assistantMetadata?.usage
      assertAssistantUsage(varUsage, {
        requirePositiveIO: true,
        providerType: def.providerType,
        modelName: def.modelName,
      })

      const hasThinkingContent = (varPayload.message?.contents || []).some(
        (c) => c?.type === 'thinking',
      )
      const hasReasoningTokens = (varUsage?.reasoningTokens || 0) > 0

      testedVariants.push({
        variant,
        inputTokens: varUsage.inputTokens,
        outputTokens: varUsage.outputTokens,
        reasoningTokens: varUsage.reasoningTokens,
        providerTotalTokens: varUsage.providerTotalTokens,
        hasThinkingContent,
        hasReasoningTokens,
        replySnippet: replyText.slice(0, 80),
      })
    } finally {
      await cleanupChatSpaceSession(ctx, varSpace?.id, varSessionId)
      await cleanupAgent(ctx, varAgent)
    }
  }

  ctx.writeArtifact(
    `real-reasoning-levels-${def.idSuffix}.json`,
    safeDiagnosticJson(
      {
        modelDef: {
          providerName: def.providerName,
          modelName: def.modelName,
          providerType: def.providerType,
        },
        testedVariants,
      },
      2,
    ),
  )
}

for (const def of REAL_MODEL_DEFINITIONS) {
  registerCase({
    id: `real.reasoning_levels.${def.idSuffix}`,
    modelIdSuffix: def.idSuffix,
    level: 'L2',
    title: `${def.title} 多推理级别烟雾测试`,
    requires: ['real'],
    docs: `验证 ${def.modelName}：遍历所有声明变体（${def.variants.join(', ')}），为每个 variant 创建临时 Agent 运行简短推理任务，断言无 ASSISTANT_ERROR、回复含正确结果 899 与 marker、校验七字段用量及代数等式，记录 thinking/reasoning 证据，写脱敏 artifact`,
    async run(ctx) {
      await runRealReasoningLevelsSmoke(ctx, def)
    },
  })
}

// ---------------------------------------------------------------------------
// 3. 图片输入：32 × 32、每个像素均为 RGB(255, 0, 0) 的 PNG。
// ---------------------------------------------------------------------------

const RED_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAIAAAD8GO2jAAAAKElEQVR4nO3NsQ0AAAzCMP5/un0CNkuZ41wybXsHAAAAAAAAAAAAxR4yw/wuPL6QkAAAAABJRU5ErkJggg==',
  'base64',
)

for (const def of REAL_MODEL_DEFINITIONS.filter((model) => model.imageInput)) {
  registerCase({
    id: `real.image_input.${def.idSuffix}`,
    modelIdSuffix: def.idSuffix,
    level: 'L2',
    title: `${def.title} 真实图片输入`,
    requires: ['real', 'storage'],
    docs: `向 ${def.modelName}（${def.variant}）发送纯红 PNG 的 USER_MESSAGE 附件，要求用一个英文单词回答颜色；断言无 ASSISTANT_ERROR、回复含 red、七字段用量完整，并记录脱敏结果`,
    async run(ctx) {
      const { modelName, variant, model } = await resolveRealModel(ctx, def)
      assert(model.config?.abilities?.inputModalities?.includes('IMAGE'), `${modelName} must declare IMAGE input`)
      const name = `e2e-image-${def.idSuffix}-${cid().slice(0, 8)}`
      let agent = null
      let space = null
      let sessionId = null
      try {
        agent = (await ctx.call('POST', '/api/platform/agents', {
          name,
          description: `Temporary image input agent for ${def.title}.`,
          systemPrompt: 'Answer the user directly without calling tools.',
          driver: 'builtin',
          defaultModelId: model.id,
          variant,
          tools: [],
          skillIds: [],
          useProjectSkills: false,
          allowDelegation: false,
          subagentIds: [],
          launchArgs: [],
        })).json
        space = { id: await ctx.createSpace(name) }
        const message = [{ type: 'TEXT', text: 'What color is the image? Reply with exactly one English word.' }]
        const upload = await uploadPng(ctx, RED_PNG, 'red.png')
        message.push({ type: 'ATTACHMENT', uploadId: upload.id })
        const environments = await listEnvironments(ctx)
        const environment = environments.find((candidate) => candidate.status === 'READY')
        assert(environment, 'ChatSpace image session requires a READY Environment')
        const created = await createChatSpaceSession(ctx, space.id, {
          idempotencyKey: cid(),
          title: name,
          environmentId: environment.id,
          cwd: realWorkspaceRoot(),
          agentId: agent.id,
          contents: message,
        })
        sessionId = created.sessionId
        const threadId = String(created.threadId)
        const thread = await waitForQuiescentThread(ctx, threadId, { timeoutMs: 180_000, intervalMs: 500 })
        assert(thread.status === 'IDLE', `image input thread not IDLE: ${thread.status}`)
        const { entries } = await getThreadSnapshot(ctx, threadId)
        assert(!entries.some((entry) => entryType(entry) === 'ASSISTANT_ERROR'), 'unexpected ASSISTANT_ERROR for image input')
        const assistant = normalAssistantEntries(entries).at(-1)
        assert(assistant && /\bred\b/i.test(messageText(assistant)), 'expected assistant reply to contain red')
        const usage = parseEntryPayload(assistant).assistantMetadata?.usage
        assertAssistantUsage(usage, { requirePositiveIO: true })
        const { inputTokens, outputTokens, reasoningTokens, cacheReadTokens, cacheWriteTokens, cacheWriteByTtl, providerTotalTokens } = usage
        ctx.writeArtifact(`real-image-input-${def.idSuffix}.json`, safeDiagnosticJson({
          modelName,
          variant,
          matchedExpectedColor: true,
          usage: { inputTokens, outputTokens, reasoningTokens, cacheReadTokens, cacheWriteTokens, cacheWriteByTtl, providerTotalTokens },
        }, 2))
      } finally {
        await cleanupChatSpaceSession(ctx, space?.id, sessionId)
        await cleanupAgent(ctx, agent)
      }
    },
  })

  registerCase({
    id: `real.tool_read_image.${def.idSuffix}`,
    modelIdSuffix: def.idSuffix,
    level: 'L2',
    title: `${def.title} 真实 read 工具读图`,
    requires: ['real', 'tools', 'storage'],
    docs: `把纯红 PNG 写入 DAEMON_ENV_ROOT，创建开启 read 工具的临时 Agent，让 ${def.modelName}（${def.variant}）调用 read 读图并用一个英文单词回答颜色；断言 read 成功且结果含图片、无 ASSISTANT_ERROR、回复含 red、七字段用量完整，并记录脱敏结果`,
    async run(ctx) {
      const { modelName, variant, model } = await resolveRealModel(ctx, def)
      assert(model.config?.abilities?.inputModalities?.includes('IMAGE'), `${modelName} must declare IMAGE input`)
      const name = `e2e-read-image-${def.idSuffix}-${cid().slice(0, 8)}`
      let agent = null
      let space = null
      let sessionId = null
      let fixturePath = null
      try {
        agent = (await ctx.call('POST', '/api/platform/agents', {
          name,
          description: `Temporary read-tool image agent for ${def.title}.`,
          systemPrompt: 'Call the read tool on the requested image path, then reply with exactly one English word naming its color.',
          driver: 'builtin',
          defaultModelId: model.id,
          variant,
          tools: ['read'],
          skillIds: [],
          useProjectSkills: false,
          allowDelegation: false,
          subagentIds: [],
          launchArgs: [],
        })).json
        const envRoot = realWorkspaceRoot()
        fixturePath = path.join(envRoot, `${name}.png`)
        writeFileSync(fixturePath, RED_PNG)
        space = { id: await ctx.createSpace(name) }
        const message = [{
          type: 'TEXT',
          text: `Use the read tool with ${JSON.stringify({ path: fixturePath })} to inspect the image. What color is the image? Reply with exactly one English word.`,
        }]
        const environments = await listEnvironments(ctx)
        const environment = environments.find(
          (candidate) =>
            candidate.status === 'READY' && (!ctx.daemonEnv || candidate.name === ctx.daemonEnv),
        )
        assert(environment, 'ChatSpace image session requires a READY Environment')
        const created = await createChatSpaceSession(ctx, space.id, {
          idempotencyKey: cid(),
          title: name,
          environmentId: environment.id,
          cwd: envRoot,
          agentId: agent.id,
          contents: message,
        })
        sessionId = created.sessionId
        const threadId = String(created.threadId)
        const thread = await waitForQuiescentAllowingTool(ctx, threadId, 'read', {
          timeoutMs: 180_000,
          intervalMs: 500,
        })
        assert(thread.status === 'IDLE', `tool read image thread not IDLE: ${thread.status}`)
        const { entries } = await getThreadSnapshot(ctx, threadId)
        assert(!entries.some((entry) => entryType(entry) === 'ASSISTANT_ERROR'), 'unexpected ASSISTANT_ERROR for tool read image')
        requireReadImageResource(entries)
        const assistant = normalAssistantEntries(entries).at(-1)
        assert(assistant && /\bred\b/i.test(messageText(assistant)), 'expected assistant reply to contain red')
        const usage = parseEntryPayload(assistant).assistantMetadata?.usage
        assertAssistantUsage(usage, { requirePositiveIO: true })
        const { inputTokens, outputTokens, reasoningTokens, cacheReadTokens, cacheWriteTokens, cacheWriteByTtl, providerTotalTokens } = usage
        ctx.writeArtifact(`real-tool-read-image-${def.idSuffix}.json`, safeDiagnosticJson({
          modelName,
          variant,
          matchedExpectedColor: true,
          usage: { inputTokens, outputTokens, reasoningTokens, cacheReadTokens, cacheWriteTokens, cacheWriteByTtl, providerTotalTokens },
        }, 2))
      } finally {
        if (fixturePath) rmSync(fixturePath, { force: true })
        await cleanupChatSpaceSession(ctx, space?.id, sessionId)
        await cleanupAgent(ctx, agent)
      }
    },
  })
}

// ---------------------------------------------------------------------------
// 4. 共享真实模型 case
// ---------------------------------------------------------------------------

registerCase({
  id: 'real.task_delegation',
  level: 'L2',
  title: '真实 task 委派创建 durable 子 Thread',
  requires: ['real', 'tools'],
  docs: '父 ModelInvocation 冻结 subagent allowlist 并调用内部 task；task 立即返回后台任务，tool_result{toolName:"task", rendererKey:"task", detailsJson} 精确为 kind=job.started/jobId/jobKind/threadId/title，正文告知 Job ID 与 thread_id；子 Thread 由 details.threadId 定位，其不可变执行父关系 HarnessThreadDTO.parentThreadId=父 Thread，且子 ROOT payload 只有 settings（无 subagentContext）；子 Thread 完成后父 Thread 恰好收到一条 kind=JOB_RESULT 通知，sourceThreadId 等于子 Thread，job 含本次任务 ID、当前 Agent 名称和子报告，并自动续跑父模型产出包含子报告的答复；模型由 --real-model 显式选择；未指定时来自 E2E_BUILTIN_MODEL（默认 minimax_anthropic），实际选择写入 artifact',
  async run(ctx) {
    const model = await requireBuiltinModel(ctx)
    const modelChoice = builtinModelChoice(model)
    const suffix = cid().slice(0, 8)
    const marker = `SUBAGENT-E2E-${process.hrtime.bigint()}`
    let childAgent = null
    let parentAgent = null
    let space = null
    let sessionId = null
    let parentThreadId = null
    try {
      childAgent = (
          await ctx.call('POST', '/api/platform/agents', {
            name: `e2e-task-child-${suffix}`,
            description: 'Return the requested marker without using tools.',
            systemPrompt:
              'You are an E2E subagent. Follow the delegated prompt exactly and return only its requested marker.',
            driver: 'builtin',
            defaultModelId: model.model.id,
            variant: model.variant,
            tools: [],
            skillIds: [],
            useProjectSkills: false,
            allowDelegation: false,
            subagentIds: [],
            launchArgs: [],
          })
        ).json
      parentAgent = (
          await ctx.call('POST', '/api/platform/agents', {
            name: `e2e-task-parent-${suffix}`,
            description: 'Always delegates once to the configured child.',
            systemPrompt:
              'You delegate at most once per conversation: the only request you ever delegate is the very first '
              + `human instruction. Call task exactly once with subagent_type="${childAgent.name}" and title="Return marker" and prompt `
              + `"Return exactly ${marker}". After the task starts, do not call task again and do not claim the `
              + 'marker is available yet. Do not poll; a job wait reminder is not a result. '
              + 'When a <job_result> block arrives for that task, answer with the marker from its report.',
            driver: 'builtin',
            defaultModelId: model.model.id,
            variant: model.variant,
            tools: ['task'],
            skillIds: [],
            useProjectSkills: false,
            allowDelegation: false,
            subagentIds: [childAgent.id],
            launchArgs: [],
          })
        ).json
      assert(
        JSON.stringify(parentAgent.subagentIds) === JSON.stringify([childAgent.id]),
        safeDiagnosticJson(parentAgent),
      )
      const created = await createRealChatSpaceSession(
        ctx,
        `e2e-task-${suffix}`,
        parentAgent,
        `Use task with subagent_type "${childAgent.name}" and ask it to return exactly ${marker}.`,
      )
      space = created.space
      sessionId = created.session.sessionId
      parentThreadId = created.session.threadId
      const finalThread = await waitForQuiescentThread(ctx, parentThreadId, {
        timeoutMs: 300_000,
        intervalMs: 500,
      })
      assert(finalThread.status === 'IDLE', safeDiagnosticJson(finalThread))
      // 第一段（即时回执）快照先落盘：后续任何断言失败都必须留下持久证据，cleanup 会删除测试会话。
      const parentSnapshot = await getThreadSnapshot(ctx, parentThreadId)
      ctx.writeArtifact(
        'task-delegation-acceptance.json',
        JSON.stringify(
          sanitizeArtifact({
            modelChoice,
            thread: finalThread,
            entries: summarizeThreadHistory(parentSnapshot.entries || []),
          }),
          null,
          2,
        ),
      )
      const taskResults = collectTaskToolResults(parentSnapshot.entries || [])
      assert(
        taskResults.length === 1,
        `expected one task result: ${safeDiagnosticJson({
          taskResults,
          history: summarizeThreadHistory(parentSnapshot.entries || []),
        })}`,
      )
      const taskResult = taskResults[0]
      assert(taskResult.rendererKey === 'task', safeDiagnosticJson(taskResult))
      const taskText = (taskResult.contents || [])
        .filter((content) => content?.type === 'text')
        .map((content) => String(content.text || ''))
        .join('')
      assert(taskResult.error === false, `task execution failed: ${taskText}`)
      const details = taskResultDetails(taskResult)
      const taskId = details.threadId
      assert(taskText.includes(details.jobId), `task result missing jobId: ${taskText}`)
      assert(taskText.includes(`thread_id: ${taskId}.`), `task result missing thread_id: ${taskText}`)
      assert(taskText.includes('Results will be delivered automatically. Do not poll.'), `task result missing wait guidance: ${taskText}`)

      const completions = subagentResults(parentSnapshot.entries || [])
      assert(
        completions.length === 1,
        `expected exactly one JOB_RESULT notification: ${safeDiagnosticJson({
          completions,
          history: summarizeThreadHistory(parentSnapshot.entries || []),
        })}`,
      )
      const completion = completions[0]
      assert(completion.sourceThreadId === taskId, safeDiagnosticJson(completion))
      assert(completion.job.jobId === details.jobId && completion.job.childThreadId === taskId, safeDiagnosticJson(completion))
      assert(completion.job.title === details.title && completion.job.agent === childAgent.name, safeDiagnosticJson(completion))
      assert(completion.job.status === 'COMPLETED' && completion.job.report?.trim() === marker, safeDiagnosticJson(completion))

      const childSnapshot = await getThreadSnapshot(ctx, taskId)
      assert(
        String(childSnapshot.thread.sessionId) === String(sessionId),
        `child thread session ${childSnapshot.thread.sessionId} != parent session ${sessionId}`,
      )
      // 同时验证子线程的真实答复。
      const childAnswer = normalAssistantEntries(childSnapshot.entries || []).at(-1)
      assert(
        childAnswer && messageText(childAnswer).trim() === marker,
        'child assistant did not return the delegated marker',
      )
      // 子 Thread 的执行父关系与 ROOT payload 都必须符合委派契约（无 subagentContext 运行树）。
      delegatedChildFacts(parentThreadId, childSnapshot)
      assert(
        childSnapshot.thread.status === 'IDLE',
        `child thread must be settled: ${safeDiagnosticJson(childSnapshot.thread)}`,
      )
      const parentAnswer = subagentResumedAnswer(parentSnapshot.entries || [])
      assert(
        parentAnswer && messageText(parentAnswer).includes(marker),
        'parent assistant did not resume with the subagent result',
      )
      ctx.writeArtifact(
        'task-delegation.json',
        JSON.stringify(sanitizeArtifact({ modelChoice, parentSnapshot, childSnapshot, taskResult }), null, 2),
      )
    } catch (error) {
      // cleanup 会删除测试会话和 Agent，诊断必须先落盘；best-effort，绝不覆盖原始失败。
      await captureThreadFailureDiagnostics(ctx, parentThreadId, 'task-delegation', { modelChoice })
      throw error
    } finally {
      await cleanupChatSpaceSession(ctx, space?.id, sessionId)
      await cleanupAgent(ctx, parentAgent)
      await cleanupAgent(ctx, childAgent)
    }
  },
})

registerCase({
  id: 'real.stop_partial_continue',
  level: 'L2',
  title: '真实流式 /stop 持久化 partial、exact replay 并继续新一轮',
  requires: ['real'],
  docs: '使用 --real-model 选中的模型（未指定时使用 minimax-anthropic/MiniMax-M3）：创建显式绑定所选模型的无工具 Agent 与空闲 ChatSpace Thread（不调用真实 Provider）；随后经 POST /api/harness/threads/{threadId}/turns 以 Thread head、Agent 和 initialPrompt 启动真实 turn；首个非空 text/thinking delta 后 stop（stopRequestId + version CAS）=> stop status STOPPED、thread.executionControl STOPPED（Thread status 保持活动三态）、version+1、stoppedThreads[] 目标回执 stopBoundaryEntryId 非空、durable ASSISTANT_ABORTED 关闭旧 turn；用例等待异步退出确认及两次稳定 IDLE 快照，以 IDLE + STOPPED 建立退出基线（确认可独立推进 version，不改变 barrier head）；再以同 stopRequestId + 原 expectedVersion exact replay => status REPLAYED、同回执 stopBoundaryEntryId、相对退出基线 head/version 不变；API 本身允许收敛前重放，但新 USER 续写须等收敛；真实 turn 区间（initialMarker 之后）无 ASSISTANT_ERROR/无 normal assistant；follow-up 位于收敛基线后并仅产生一个新 assistant MESSAGE',
  async run(ctx) {
    const selectedModel = await requireSharedRealModel(ctx)

    const initialMarker = `STOP-PARTIAL-${cid()}`
    const followUpMarker = `FOLLOW-UP-${cid()}`
    const initialPrompt =
      `${initialMarker}\n`
      + '不要调用任何工具。请立即开始逐行输出 120 行短句，每行都以“流式验证”开头并带连续编号；'
      + '不要总结，不要提前结束。'
    const followUpPrompt =
      `${followUpMarker}\n只回复单词 CONTINUED，不要调用工具，不要解释。`

    const suffix = cid().slice(0, 8)
    let tempAgent = null
    let space = null
    let sessionId = null
    try {
      const { json: agentJson } = await ctx.call('POST', '/api/platform/agents', {
        name: `e2e-stop-agent-${suffix}`,
        description: 'Temporary agent for stop partial test.',
        systemPrompt: 'Follow instructions strictly.',
        driver: 'builtin',
        defaultModelId: selectedModel.model.id,
        variant: selectedModel.variant,
        tools: [],
        skillIds: [],
        useProjectSkills: false,
        allowDelegation: false,
        subagentIds: [],
        launchArgs: [],
      })
      tempAgent = agentJson

      const environments = await listEnvironments(ctx)
      const environment = environments.find((candidate) => candidate.status === 'READY')
      assert(environment, 'stop partial session creation requires a READY Environment')
      space = { id: await ctx.createSpace(`e2e-stop-partial-${suffix}`) }
      const bootstrapped = await createChatSpaceSession(ctx, space.id, {
        idempotencyKey: cid(),
        title: `e2e-stop-partial-${suffix}`,
        environmentId: environment.id,
        cwd: realWorkspaceRoot(),
        agentId: tempAgent.id,
        contents: null,
      })
      sessionId = bootstrapped.sessionId
      const tid = bootstrapped.threadId
      const idle = await waitForQuiescentThread(ctx, tid, { timeoutMs: 60_000, intervalMs: 100 })

      const { signal: firstDelta, startResult } =
        await waitForModelContentDeltaAfterEventSubscribed(
          ctx,
          tid,
          () =>
            submitTurn(ctx, tid, {
              idempotencyKey: cid(),
              expectedHeadEntryId: idle.headEntryId,
              agentId: tempAgent.id,
              contents: [{ type: 'TEXT', text: initialPrompt }],
            }),
          { timeoutMs: 90_000 },
        )
      assert(
        startResult?.threadId === tid && startResult.controlId,
        `initial turn receipt: ${safeDiagnosticJson(startResult)}`,
      )
      assert(firstDelta.text.trim(), `expected non-empty text delta: ${safeDiagnosticJson(firstDelta)}`)

      const beforeStop = await getThread(ctx, tid)
      const stopRequestId = cid()
      const expectedVersion = beforeStop.version
      const stop = await stopThread(ctx, tid, {
        controlId: startResult.controlId,
        stopRequestId,
        expectedVersion,
      })
      assert(stop.status === 'STOPPED', safeDiagnosticJson(stop))
      assert(stop.thread.executionControl === 'STOPPED', safeDiagnosticJson(stop.thread))
      const stopReceipt = stop.stoppedThreads.find((receipt) => receipt.threadId === tid)
      assert(stopReceipt, `target stop receipt missing: ${safeDiagnosticJson(stop)}`)
      assert(stopReceipt.stopRequestId === stopRequestId, safeDiagnosticJson(stopReceipt))
      assert(
        stopReceipt.stopBoundaryEntryId != null,
        safeDiagnosticJson(stopReceipt),
      )
      assert(
        BigInt(stop.thread.version) === BigInt(beforeStop.version) + 1n,
        `active stop must bump version by one: ${safeDiagnosticJson({ beforeStop, stop })}`,
      )

      const entriesAfterStop = await snapshotEntries(ctx, tid)
      const abortedEntries = entriesAfterStop.filter((entry) => entryType(entry) === 'ASSISTANT_ABORTED')
      assert(
        abortedEntries.length === 1,
        `expected exactly one ASSISTANT_ABORTED: ${safeDiagnosticJson(entriesAfterStop)}`,
      )
      const abortedEntry = abortedEntries[0]
      assertAssistantAbortedEntry(abortedEntry)
      const initialUserIndex = findUserEntryIndex(entriesAfterStop, initialMarker)
      assert(initialUserIndex >= 0, `initial USER entry missing: ${safeDiagnosticJson(entriesAfterStop)}`)
      const realTurnEntries = entriesAfterStop.slice(initialUserIndex)
      assert(
        !realTurnEntries.some((entry) => entryType(entry) === 'ASSISTANT_ERROR'),
        `expected partial aborted barrier, not ASSISTANT_ERROR: ${safeDiagnosticJson(realTurnEntries)}`,
      )
      assert(
        normalAssistantEntries(realTurnEntries).length === 0,
        `stopped invocation must not materialize a normal assistant MESSAGE: ${safeDiagnosticJson(realTurnEntries)}`,
      )
      const abortedIndex = entriesAfterStop.findIndex(
        (entry) => String(entry.entryId) === String(abortedEntry.entryId),
      )
      assert(
        abortedIndex > initialUserIndex,
        `ASSISTANT_ABORTED must follow initial USER: ${safeDiagnosticJson(entriesAfterStop)}`,
      )

      // 首次 Stop 返回 STOPPED 控制时，异步 exit ledger 仍可能未确认，Thread 保持 RUNNING；
      // 必须先等到完整快照双观测收敛的退出基线，再把 replay 的 head/version 与该基线比较。
      const exitBaseline = await waitForQuiescentThread(ctx, tid, {
        timeoutMs: 60_000,
        intervalMs: 100,
      })
      assert(
        exitBaseline.executionControl === 'STOPPED',
        `converged exit baseline must remain STOPPED: ${safeDiagnosticJson(exitBaseline)}`,
      )
      assert(
        String(exitBaseline.headEntryId) === String(stop.thread.headEntryId),
        `exit confirmation must not move the stopped turn head: ${safeDiagnosticJson({ stop, exitBaseline })}`,
      )
      const convergedEntries = await snapshotEntries(ctx, tid)
      const convergedAbortedEntries = convergedEntries.filter(
        (entry) => entryType(entry) === 'ASSISTANT_ABORTED',
      )
      assert(
        convergedAbortedEntries.length === 1
          && String(convergedAbortedEntries[0].entryId) === String(abortedEntry.entryId),
        `exit confirmation must preserve the durable aborted barrier: ${safeDiagnosticJson(convergedEntries)}`,
      )

      const replay = await stopThread(ctx, tid, {
        controlId: startResult.controlId,
        stopRequestId,
        expectedVersion,
      })
      assert(replay.status === 'REPLAYED', safeDiagnosticJson(replay))
      const replayReceipt = replay.stoppedThreads.find((receipt) => receipt.threadId === tid)
      assert(replayReceipt, `replay target receipt missing: ${safeDiagnosticJson(replay)}`)
      assert(
        String(replayReceipt.stopBoundaryEntryId) === String(stopReceipt.stopBoundaryEntryId),
        `replay must identify the same stopped TURN_END: ${safeDiagnosticJson({ stop, replay })}`,
      )
      assert(replayReceipt.cancelledCommandCount === 0, safeDiagnosticJson(replayReceipt))
      assert(
        String(replay.thread.headEntryId) === String(exitBaseline.headEntryId)
          && String(replay.thread.version) === String(exitBaseline.version),
        `replay must not mutate the converged Thread baseline: ${safeDiagnosticJson({ exitBaseline, replay })}`,
      )
      ctx.writeArtifact(
        'stop-partial-after-stop.json',
        JSON.stringify(
          sanitizeArtifact({ firstDelta, beforeStop, stop, exitBaseline, replay, entriesAfterStop }),
          null,
          2,
        ),
      )

      const followUp = await submitTurn(ctx, tid, {
        idempotencyKey: cid(),
        expectedHeadEntryId: exitBaseline.headEntryId,
        agentId: tempAgent.id,
        contents: [{ type: 'TEXT', text: followUpPrompt }],
      })
      assert(followUp.threadId === tid && followUp.controlId, `follow-up turn receipt: ${safeDiagnosticJson(followUp)}`)
      const finalThread = await waitForQuiescentThread(ctx, tid, {
        timeoutMs: 120_000,
        intervalMs: 500,
      })
      const finalEntries = await snapshotEntries(ctx, tid)
      const finalAbortedEntries = finalEntries.filter((entry) => entryType(entry) === 'ASSISTANT_ABORTED')
      assert(
        finalAbortedEntries.length === 1
          && String(finalAbortedEntries[0].entryId) === String(abortedEntry.entryId),
        `aborted barrier changed after follow-up: ${safeDiagnosticJson(finalEntries)}`,
      )

      const finalInitialUserIndex = findUserEntryIndex(finalEntries, initialMarker)
      assert(
        finalInitialUserIndex >= 0,
        `initial USER entry missing after follow-up: ${safeDiagnosticJson(finalEntries)}`,
      )
      const finalAbortedIndex = finalEntries.findIndex(
        (entry) => String(entry.entryId) === String(abortedEntry.entryId),
      )
      const followUpIndex = findUserEntryIndex(finalEntries, followUpMarker)
      const finalEntriesAfterInitial = finalEntries.slice(finalInitialUserIndex)
      const finalRealTurnAssistants = normalAssistantEntries(finalEntriesAfterInitial)
      assert(
        finalRealTurnAssistants.length === 1,
        `expected exactly one normal assistant for follow-up: ${safeDiagnosticJson(finalEntries)}`,
      )
      const finalAssistantIndex = finalEntries.findIndex(
        (entry) => String(entry.entryId) === String(finalRealTurnAssistants[0].entryId),
      )
      assert(
        finalInitialUserIndex < finalAbortedIndex
          && finalAbortedIndex < followUpIndex
          && followUpIndex < finalAssistantIndex,
        `expected USER -> ASSISTANT_ABORTED -> follow-up USER -> assistant MESSAGE: ${safeDiagnosticJson(finalEntries)}`,
      )
      assert(
        !finalEntriesAfterInitial.some((entry) => entryType(entry) === 'ASSISTANT_ERROR'),
        `unexpected cancellation barrier after durable partial: ${safeDiagnosticJson(finalEntriesAfterInitial)}`,
      )
      ctx.writeArtifact(
        'stop-partial-continue.json',
        JSON.stringify(
          sanitizeArtifact({
            firstDelta,
            beforeStop,
            stop,
            exitBaseline,
            replay,
            entriesAfterStop,
            finalThread,
            finalEntries,
          }),
          null,
          2,
        ),
      )
    } finally {
      await cleanupChatSpaceSession(ctx, space?.id, sessionId)
      await cleanupAgent(ctx, tempAgent)
    }
  },
})

registerCase({
  id: 'branch.same_session_new_thread',
  level: 'L3',
  title: 'ChatSpace 同会话分支与续写（真实模型）',
  requires: ['real', 'branch'],
  docs: '使用 --real-model 选中的模型（未指定时使用 minimax-anthropic/MiniMax-M3）：通过 ChatSpace Thread 分支 API 在 TURN_END 切点创建同会话分支并提交新首轮消息；路径仍包含切点及此前的 assistant，且产生独立回复；源 Thread 的 head/version 不变；以相同 Idempotency-Key 重放创建请求返回原分支。',
  async run(ctx) {
    const selectedModel = await requireSharedRealModel(ctx)
    const suffix = cid().slice(0, 8)
    let agent = null
    let space = null
    let sessionId = null
    try {
      const { json: agentJson } = await ctx.call('POST', '/api/platform/agents', {
        name: `e2e-branch-agent-${suffix}`,
        description: 'Temporary agent for branch entry thread testing.',
        systemPrompt: 'Follow user instructions strictly.',
        driver: 'builtin',
        defaultModelId: selectedModel.model.id,
        variant: selectedModel.variant,
        tools: [],
        skillIds: [],
        useProjectSkills: false,
        allowDelegation: false,
        subagentIds: [],
        launchArgs: [],
      })
      agent = agentJson
      space = { id: await ctx.createSpace(`e2e-branch-space-${suffix}`) }

      const mainMarker = `MAIN-BRANCH-SEED-${cid().slice(0, 8)}`
      const environments = await listEnvironments(ctx)
      const environment = environments.find((candidate) => candidate.status === 'READY')
      assert(environment, 'ChatSpace branch session requires a READY Environment')
      const accepted = await createChatSpaceSession(ctx, space.id, {
        idempotencyKey: cid(),
        title: `branch ${suffix}`,
        environmentId: environment.id,
        cwd: realWorkspaceRoot(),
        agentId: agent.id,
        contents: [{ type: 'TEXT', text: `Reply with word OK: ${mainMarker}` }],
      })
      sessionId = accepted.sessionId
      const mainTid = accepted.threadId
      const mainQuiescent = await waitForQuiescentThread(ctx, mainTid, {
        timeoutMs: 180_000,
        intervalMs: 500,
      })
      assert(mainQuiescent.status === 'IDLE', safeDiagnosticJson(mainQuiescent))
      const mainSnapshot = await getThreadSnapshot(ctx, mainTid)
      const mainAssistants = normalAssistantEntries(mainSnapshot.entries || [])
      assert(mainAssistants.length > 0, 'missing main assistant entry')
      const assistantEntryId = String(mainAssistants.at(-1).entryId)

      const current = await getThread(ctx, mainTid)
      assert(String(current.sessionId) === String(sessionId), safeDiagnosticJson(current))
      // 工作区分支从 TURN_END 切开，不能直接使用 assistant 消息作为切点。
      const startEntryId = String(current.headEntryId)
      const startEntry = (mainSnapshot.entries || []).find(
        (entry) => String(entry.entryId) === startEntryId,
      )
      assert(
        String(startEntry?.entryType || '').toUpperCase() === 'TURN_END',
        `branch fork must start from a closed TURN_END: ${safeDiagnosticJson(mainSnapshot.entries)}`,
      )
      const mainBefore = {
        headEntryId: current.headEntryId,
        version: current.version,
      }
      const branchUserText = '在分支上只回复单词 BRANCH，不要调用工具。'
      const branchKey = cid()
      const branchInput = {
        idempotencyKey: branchKey,
        turnEndEntryId: startEntryId,
        title: `branch ${suffix}`,
        contents: [{ type: 'TEXT', text: branchUserText }],
        agentId: agent.id,
      }
      const branched = await createChatSpaceBranch(ctx, space.id, mainTid, branchInput)
      assert(String(branched.sessionId) === String(sessionId), safeDiagnosticJson(branched))
      const branchThreadId = canonicalId(branched.threadId, 'branched.threadId')
      assert(/^[1-9]\d*$/.test(String(branched.commandSequence)), safeDiagnosticJson(branched))
      canonicalId(branched.controlId, 'branched.controlId')
      const branchThread = await getThread(ctx, branchThreadId)
      assert(
        String(branchThread.sessionId) === String(sessionId)
          && branchThread.parentThreadId === null
          && branchThread.name === branchInput.title,
        safeDiagnosticJson(branchThread),
      )
      const replay = await createChatSpaceBranch(ctx, space.id, mainTid, branchInput)
      assert(
        replay.threadId === branchThreadId
          && replay.sessionId === sessionId
          && replay.commandSequence === branched.commandSequence
          && replay.controlId === branched.controlId,
        safeDiagnosticJson({ branched, replay }),
      )
      const mainAfter = await getThread(ctx, mainTid)
      assert(
        String(mainAfter.headEntryId) === String(mainBefore.headEntryId)
          && String(mainAfter.version) === String(mainBefore.version),
        safeDiagnosticJson({ before: mainBefore, after: mainAfter }),
      )

      const finalThread = await waitForQuiescentThread(ctx, branchThreadId, {
        timeoutMs: 180_000,
        intervalMs: 500,
      })
      assert(finalThread.status === 'IDLE', safeDiagnosticJson(finalThread))
      const entries = await snapshotEntries(ctx, branchThreadId)
      assert(
        entries.some((entry) => entry.entryId === startEntryId)
          && entries.some((entry) => entry.entryId === assistantEntryId),
        `branch path must retain the turn cut and its assistant output: ${safeDiagnosticJson(entries)}`,
      )
      const branchUserIndex = findUserEntryIndex(entries, branchUserText)
      const assistantIndex = entries.findIndex(
        (entry) =>
          String(entry.entryId) === String(normalAssistantEntries(entries).at(-1)?.entryId),
      )
      assert(
        branchUserIndex >= 0 && branchUserIndex < assistantIndex,
        `branch turn must follow the branch head: ${safeDiagnosticJson(entries)}`,
      )
      const branchAssistant = normalAssistantEntries(entries).at(-1)
      const text = messageText(branchAssistant)
      assert(/\bBRANCH\b/i.test(text), `expected BRANCH reply, got: ${text}`)
      assert(
        String(entries[0].sessionId) === String(sessionId),
        `session must stay unchanged: ${safeDiagnosticJson(entries[0])}`,
      )
      ctx.writeArtifact(
        'branch-snapshot.json',
        JSON.stringify(sanitizeArtifact({ finalThread, entries }), null, 2),
      )
    } finally {
      await cleanupChatSpaceSession(ctx, space?.id, sessionId)
      await cleanupAgent(ctx, agent)
    }
  },
})

registerCase({
  id: 'daemon.ready',
  level: 'L4',
  title: 'Environment GET capability 投影与 canonical 路由名称',
  requires: ['tools'],
  docs: '通过 --with-tools 启用；--daemon-env NAME 选择目标 Environment（缺省取 DAEMON_ENV_NAME 或共享默认卡片名）。Environment 在有限预算内收敛到 READY（重连窗口允许短暂 CONNECTING）；Environment id 是规范正十进制字符串和路由身份，name 是 display name；卡片投影完整 daemonConfig，并投影全部 capability（find 映射到 fs.find-files；内部能力含 fs.edit.preview、fs.write.preview、agent.context、host.directories 与 host.workspace，均非模型工具）与宿主事实 userName/homeDirectory，且不公开产品目录、raw READY metadata、工具或凭据',
  async run(ctx) {
    // 控制连接可能在重连窗口短暂显示 CONNECTING；在有限预算内等待权威 READY，再断言能力投影。
    let match = (await listEnvironments(ctx)).find(
      (environment) => environment.name === ctx.daemonEnv,
    )
    for (let attempt = 0; attempt < 180 && match?.status !== 'READY'; attempt++) {
      await sleep(500)
      match = (await listEnvironments(ctx)).find(
        (environment) => environment.name === ctx.daemonEnv,
      )
    }
    assert(match?.status === 'READY', safeDiagnosticJson(match))
    canonicalId(match.id, 'match.id')
    assert(
      typeof match.userName === 'string' && match.userName.length > 0,
      safeDiagnosticJson(match),
    )
    assert(
      typeof match.homeDirectory === 'string' && match.homeDirectory.startsWith('/'),
      safeDiagnosticJson(match),
    )
    // READY 环境公布全部细粒度能力和能力分组；ide 取决于宿主是否安装扩展，只核对存在。
    const expectedNames = [
      'agent.context', 'exec', 'file', 'fs.edit', 'fs.edit.preview', 'fs.find-files', 'fs.grep',
      'fs.read', 'fs.write', 'fs.write.preview', 'host.directories', 'host.workspace', 'ide', 'local-agent', 'lsp',
      'mcp', 'process.exec',
    ]
    const capabilities = match.capabilities || []
    assert(
      JSON.stringify(capabilities.map(({ name }) => name).sort()) === JSON.stringify(expectedNames),
      safeDiagnosticJson({ expectedNames, capabilities }),
    )
    assert(
      capabilities.every(({ name, enabled }) => name === 'ide' ? typeof enabled === 'boolean' : enabled === true),
      safeDiagnosticJson(capabilities),
    )
    // Environment 只投影公开字段；nullable 字段按 NON_NULL 规则可省略，凭据绝不属于读取结果。
    const optionalFields = [
      'note', 'lastSeenAt', 'operatingSystem', 'timeZone', 'userName',
      'homeDirectory', 'daemonVersion',
    ]
    assertExactFields(match, [
      'id', 'name', 'daemonConfig', 'configurationProblems', 'relayOnly', 'status', 'statusExpiresAt', 'capabilities', 'version',
      'createdAt', 'updatedAt', ...optionalFields.filter((key) => Object.hasOwn(match, key)),
    ], 'environment')
    assertExactFields(
      match.daemonConfig,
      [
        'bashExecutable', 'lsp', 'proxyUrl', 'mcpServers', 'builtinAgentsMdPaths', 'localAgent',
      ].filter((key) => Object.hasOwn(match.daemonConfig, key)),
      'environment.daemonConfig',
    )
    assert(Array.isArray(match.daemonConfig.builtinAgentsMdPaths), safeDiagnosticJson(match.daemonConfig))
    ctx.vars.daemonEnvironment = match
  },
})

registerCase({
  id: 'tool.read_turn',
  level: 'L4',
  title: '非 YOLO tool turn：WAITING_APPROVAL、ALLOW 后 read 内联结果',
  requires: ['real', 'tools', 'storage'],
  docs: '要求 backend S3 enabled（GlobalStorageToolResultHistoryMaterializer bean，否则 Resource 引用 fail-closed 无法进入 durable history）：Agent definition 不携带任何 Environment 绑定（environmentId 不是 Agent 字段），会话创建请求通过 environmentId 绑定 Daemon 所属环境；yolo=false 时 read ToolInvocation 进入 WAITING_APPROVAL（Thread status 为 RUNNING，审批等待不是 Thread 活动状态；ToolInvocationDTO 只暴露扁平 environmentId，无 location/environment wrapper）；approval ALLOW 指向等待审批快照的 activeControlId（同一 controlId 与 decisionId 重放）后执行；daemon 投影 32 行文本窗口，durable tool_result.contents 内联完整 canonical 文本（path/ends_with_newline/range header 与编号正文，无 lsp 行、无截断元数据）且不产生 resource；后续模型轮次在结果内联后成功返回非空 Assistant 回复并以 TURN_END(COMPLETED, continueModel=false) 收束；模型由 --real-model 显式选择；未指定时来自 E2E_BUILTIN_MODEL（默认 minimax_anthropic），实际选择写入 artifact',
  async run(ctx) {
    await getCase('daemon.ready').run(ctx)
    const model = await requireBuiltinModel(ctx)
    const modelChoice = builtinModelChoice(model)
    const suffix = cid().slice(0, 8)
    const agentName = `e2e-tool-agent-${suffix}`
    const { json: agentJson } = await ctx.call('POST', '/api/platform/agents', {
      name: agentName,
      description: 'Temporary E2E agent with the daemon read tool.',
      systemPrompt:
        'You are an E2E tool agent. For every user request, call the read tool exactly once before answering. '
        + 'When asked to inspect a file, call read with that exact path and summarize only its result.',
      driver: 'builtin',
      defaultModelId: model.model.id,
      variant: model.variant,
      tools: ['read'],
      skillIds: [],
      useProjectSkills: false,
      allowDelegation: false,
      subagentIds: [],
      launchArgs: [],
    })
    let space = null
    let sessionId = null
    let tid = null
    try {
      const toolAgent = agentJson
      assert(toolAgent?.name, safeDiagnosticJson(agentJson))
      // Environment 不是 Agent 的字段：请求体或响应出现 environmentId 都说明契约漂移。
      assertExactFields(
        toolAgent,
        [
          'id', 'name', 'driver', 'tools', 'skillIds', 'useProjectSkills', 'allowDelegation', 'subagentIds', 'launchArgs',
          'sharedSpaceCount', 'version', 'createdAt', 'updatedAt',
          ...['description', 'systemPrompt', 'defaultModelId', 'variant', 'runtime', 'model', 'effort', 'nativeAgent']
            .filter((key) => Object.hasOwn(toolAgent, key)),
        ],
        'AgentDTO',
      )
      assert(
        JSON.stringify(toolAgent.tools) === JSON.stringify(['read'])
          && JSON.stringify(toolAgent.skillIds) === JSON.stringify([])
          && toolAgent.useProjectSkills === false
          && JSON.stringify(toolAgent.subagentIds) === JSON.stringify([]),
        `temporary tool Agent must include tools=[read], skillIds=[], useProjectSkills=false, subagentIds=[]: ${safeDiagnosticJson(toolAgent)}`,
      )
      const envRoot = realWorkspaceRoot()
      // 文件工具只接受目标 Daemon 上的绝对 path，不携带 workdir。
      const fixturePath = path.join(envRoot, 'e2e-resource.txt')
      const fixtureLines = Array.from(
        { length: 32 },
        (_, index) => `E2E-RESOURCE-FIXTURE-${String(index).padStart(2, '0')} ${'x'.repeat(512)}`,
      )
      const fixtureContent = `${fixtureLines.join('\n')}\n`
      // 32 行 × 512 字符 fixture 落在 TextReadWindow 的 2000 行 / 51200 字节窗口内：header 只有
      // path/ends_with_newline/range，没有截断元数据，该文件类型也没有可用 LSP 服务器（lsp 行省略）。
      const expectedReadOutput = [
        `path: ${fixturePath}`,
        'ends_with_newline: yes',
        `range: 1:1-${fixtureLines.length}:${fixtureLines[0].length}`,
        '',
        ...fixtureLines.map(
          (line, index) => `${String(index + 1).padStart(2, ' ')}|${line}`,
        ),
      ].join('\n')
      writeFileSync(fixturePath, fixtureContent)
      const environment = (await listEnvironments(ctx)).find((candidate) => candidate.name === ctx.daemonEnv)
      assert(environment, `daemon Environment ${ctx.daemonEnv} is missing`)
      const placement = { environmentId: environment.id, cwd: envRoot }
      space = { id: await ctx.createSpace(`e2e-tool-space-${suffix}`) }
      const created = await createChatSpaceSession(ctx, space.id, {
        idempotencyKey: cid(),
        title: `e2e-tool-space-${suffix}`,
        ...placement,
        agentId: toolAgent.id,
        contents: [{
          type: 'TEXT',
          text: `必须调用 read 工具读取文件 e2e-resource.txt，使用参数 ${JSON.stringify({ path: fixturePath })}，不要猜测或跳过工具，然后用一句话总结读取结果。`,
        }],
      })
      sessionId = created.sessionId
      tid = created.threadId
      const createdThread = await getThread(ctx, tid)
      assertRootYoloEnabled(createdThread, false)
      assertExactFields(createdThread.branchSettings, ['agentId', 'agentName', 'driver', 'execution', 'modelName', 'variant'], 'thread branchSettings')
      await assertChatSpaceSessionPlacement(ctx, space.id, sessionId, placement)
      let waiting = null
      let readInvocation = null
      let terminal = null
      for (let i = 0; i < 120; i++) {
        const current = await getThreadSnapshot(ctx, tid)
        // 审批等待是 ToolInvocation 的事实；Thread 自身仍是 RUNNING，不能把 RUNNING 当成审批。
        readInvocation = (current.toolInvocations || []).find(
          (invocation) =>
            invocation.toolName === 'read' && invocation.status === 'WAITING_APPROVAL',
        )
        if (readInvocation) {
          waiting = current
          break
        }
        if (
          current.thread.status === 'IDLE'
          && (current.entries || []).some((entry) => entryType(entry) === 'TURN_END')
        ) {
          terminal = current
          break
        }
        await sleep(1000)
      }
      assert(
        waiting,
        `never reached read WAITING_APPROVAL on thread ${tid}: ${safeDiagnosticJson(terminal)}`,
      )
      assert(readInvocation, `no WAITING_APPROVAL read invocation: ${safeDiagnosticJson(waiting)}`)
      assert(readInvocation.status === 'WAITING_APPROVAL', safeDiagnosticJson(readInvocation))
      assertExactFields(readInvocation, [
        'id', 'threadId', 'childThreadId', 'turnStartEntryId', 'assistantEntryId', 'callIndex', 'status',
        'attempt', 'toolCallId', 'queuedBehindToolCallId', 'toolName', 'rendererKey',
        'environmentId', 'requiredEnvironmentId', 'requiredEnvironmentName',
        'environmentWaitFreshnessAt', 'waitingForEnvironment', 'argumentsJson', 'approval',
        'result', 'error', 'createdAt', 'updatedAt',
      ], 'tool invocation')
      assert(
        readInvocation.toolName === 'read',
        `WAITING read invocation must identify the read tool by name: ${safeDiagnosticJson(readInvocation)}`,
      )
      // 只有 task 调用会投影 durable Join 子 Thread；read 调用显式序列化为 null。
      assert(
        readInvocation.childThreadId === null,
        `read invocation must not project a child thread: ${safeDiagnosticJson(readInvocation)}`,
      )
      assert(
        readInvocation.environmentId === ctx.vars.daemonEnvironment.id,
        `read invocation must freeze the Agent-owned EnvironmentId: ${safeDiagnosticJson({
          readInvocation,
          expectedEnvironmentId: ctx.vars.daemonEnvironment.id,
        })}`,
      )
      assert(
        readInvocation.toolCallId
          && Number.isSafeInteger(readInvocation.attempt)
          && readInvocation.attempt === 0,
        safeDiagnosticJson(readInvocation),
      )
      // durable frozen arguments 必须保留绝对 path。
      const readArguments = JSON.parse(readInvocation.argumentsJson || '{}')
      assert(
        readArguments.path === fixturePath,
        `read arguments must carry an absolute path: ${safeDiagnosticJson(readArguments)}`,
      )
      const approval = readInvocation.approval ?? {}
      assert(
        approval.required === true && approval.decision == null,
        `approval must be required and undecided: ${safeDiagnosticJson(approval)}`,
      )
      ctx.writeArtifact(
        'waiting-approval.json',
        JSON.stringify(sanitizeArtifact({ waiting, readInvocation }), null, 2),
      )

      const decisionId = cid()
      // 审批和重放都指向观测到 WAITING_APPROVAL 的同一回合。
      const decision = { controlId: waiting.activeControlId, decision: 'ALLOW', decisionId, reason: null }
      const decided = await approveToolInvocation(ctx, tid, readInvocation.id, decision)
      assert(String(decided.id) === String(readInvocation.id), safeDiagnosticJson(decided))
      assert(decided.status === 'READY', safeDiagnosticJson(decided))
      const decidedApproval = decided.approval ?? {}
      assert(
        decidedApproval.decision === 'ALLOWED' && decidedApproval.decisionId === decisionId,
        `durable decision is ALLOWED (input is ALLOW): ${safeDiagnosticJson(decidedApproval)}`,
      )
      const replay = await approveToolInvocation(ctx, tid, readInvocation.id, decision)
      const replayApproval = replay.approval ?? {}
      assert(
        replayApproval.decision === 'ALLOWED'
          && replayApproval.decidedAt === decidedApproval.decidedAt,
        `approval replay must keep the original decision: ${safeDiagnosticJson(replayApproval)}`,
      )

      const finalThread = await waitForQuiescentThread(ctx, tid, {
        timeoutMs: 180_000,
        intervalMs: 500,
      })
      assert(finalThread.status === 'IDLE', safeDiagnosticJson(finalThread))
      const finalSnapshot = await getThreadSnapshot(ctx, tid)
      const finalEntries = finalSnapshot.entries || []
      assert(
        !finalEntries.some((entry) => entryType(entry) === 'ASSISTANT_ERROR'),
        `completed tool turn must not contain ASSISTANT_ERROR: ${safeDiagnosticJson(finalEntries)}`,
      )
      const assistantEntries = normalAssistantEntries(finalEntries)
      const finalAssistant = assistantEntries.at(-1)
      assert(
        finalAssistant && messageText(finalAssistant).trim().length > 0,
        `completed tool turn must contain a non-empty final assistant reply: ${safeDiagnosticJson(finalEntries)}`,
      )
      const turnEndEntries = finalEntries.filter((entry) => entryType(entry) === 'TURN_END')
      assert(
        turnEndEntries.length > 0,
        `completed tool turn must contain TURN_END: ${safeDiagnosticJson(finalEntries)}`,
      )
      const lastTurnEnd = parseEntryPayload(turnEndEntries.at(-1))
      assert(
        lastTurnEnd.outcome === 'COMPLETED'
          && lastTurnEnd.continueModel === false
          && lastTurnEnd.reason == null
          && lastTurnEnd.closeRequestId == null,
        `expected final COMPLETED TURN_END: ${safeDiagnosticJson(lastTurnEnd)}`,
      )
      assert(
        finalSnapshot.toolInvocations.length === 0,
        `IDLE snapshot exposes no tool siblings: ${safeDiagnosticJson(finalSnapshot.toolInvocations)}`,
      )
      const toolEntries = finalEntries.filter((entry) => {
        if (entryType(entry) !== 'MESSAGE') return false
        const payload = parseEntryPayload(entry)
        return payload.message?.role === 'TOOL'
      })
      assert(
        toolEntries.length > 0,
        `no durable TOOL MESSAGE entry: ${safeDiagnosticJson(finalSnapshot.entries)}`,
      )
      const toolResultContents = []
      for (const entry of toolEntries) {
        const contents = parseEntryPayload(entry).message?.contents || []
        for (const content of contents) {
          if (content?.type !== 'tool_result') continue
          toolResultContents.push(content)
        }
      }
      assert(
        toolResultContents.length > 0,
        `tool_result contents missing: ${safeDiagnosticJson(finalSnapshot.entries)}`,
      )
      // 归属验证：durable tool_result 必须精确对应该次已 ALLOW 的 read 调用。
      const readResults = toolResultContents.filter((content) => content.toolName === 'read')
      assert(
        readResults.length === 1,
        `expected exactly one durable read tool_result: ${safeDiagnosticJson(toolResultContents)}`,
      )
      const readResult = readResults[0]
      assert(
        readResult.toolCallId === readInvocation.toolCallId,
        `read tool_result must belong to the approved call ${readInvocation.toolCallId}: ${safeDiagnosticJson(readResult)}`,
      )
      assert(
        readResult.error === false,
        `read tool_result must succeed: ${safeDiagnosticJson(readResult)}`,
      )
      // 内容完整性：durable history 必须内联 TextReadWindow 的完整 canonical 投影（header + 编号正文），
      // 既不能少一段，也不能被终态链路换成 resource 预览。
      const readContents = readResult.contents || []
      assert(
        readContents.length === 1
          && readContents[0]?.type === 'text'
          && readContents[0].text === expectedReadOutput,
        `read tool_result must inline the complete canonical read projection: ${safeDiagnosticJson({
          expectedReadOutput,
          readContents,
        })}`,
      )
      ctx.writeArtifact(
        'tool-turn-final.json',
        JSON.stringify(sanitizeArtifact({ modelChoice, finalThread, finalSnapshot }), null, 2),
      )
    } catch (error) {
      // cleanup 会删除测试会话和 Agent，诊断必须先落盘；best-effort，绝不覆盖原始失败。
      await captureThreadFailureDiagnostics(ctx, tid, 'tool-read-turn', { modelChoice })
      throw error
    } finally {
      await cleanupChatSpaceSession(ctx, space?.id, sessionId)
      await cleanupAgent(ctx, { name: agentName })
    }
  },
})

// ---------------------------------------------------------------------------
// 4. 辅助函数
// ---------------------------------------------------------------------------

function assertAssistantAbortedEntry(entry) {
  const payload = parseEntryPayload(entry)
  assert(
    Object.keys(payload).length === 1 && Object.hasOwn(payload, 'message'),
    `ASSISTANT_ABORTED must contain only message: ${safeDiagnosticJson(payload)}`,
  )
  assert(
    payload.message?.role === 'ASSISTANT' && Array.isArray(payload.message?.contents),
    `invalid ASSISTANT_ABORTED message: ${safeDiagnosticJson(payload)}`,
  )
  const contents = payload.message.contents
  assert(contents.length > 0, `ASSISTANT_ABORTED contents must not be empty: ${safeDiagnosticJson(payload)}`)
  for (const content of contents) {
    assert(
      content
      && typeof content === 'object'
      && !Array.isArray(content)
      && (content.type === 'text' || content.type === 'thinking')
      && typeof content.text === 'string',
      `ASSISTANT_ABORTED contains unsafe content: ${safeDiagnosticJson(content)}`,
    )
    assert(
      Object.keys(content).sort().join(',') === 'text,type',
      `ASSISTANT_ABORTED content has unexpected fields: ${safeDiagnosticJson(content)}`,
    )
  }
  assert(
    contents.some((content) => content.text.trim()),
    `expected non-empty durable partial content: ${safeDiagnosticJson(payload)}`,
  )
}

function entryType(entry) {
  return String(entry?.entryType || '').toUpperCase()
}

/**
 * 从 Thread 快照 Entry 中收集 `task` 工具的即时回执：真实 wire 是 `MESSAGE` + `role=TOOL` +
 * `tool_result{toolName:"task"}`，正文是可读英文接受说明。
 */
export function collectTaskToolResults(entries) {
  const results = []
  for (const entry of entries || []) {
    if (entryType(entry) !== 'MESSAGE') continue
    const message = parseEntryPayload(entry).message
    if (message?.role !== 'TOOL') continue
    for (const content of message.contents || []) {
      if (content?.type === 'tool_result' && content.toolName === 'task') {
        results.push(content)
      }
    }
  }
  return results
}

/**
 * 解析异步 `task` 工具结果的 `detailsJson`：当前 wire 固定为
 * `{kind:"job.started", jobId, jobKind:"SUBAGENT", threadId, title}`。
 */
export function taskResultDetails(content) {
  assert(
    content && typeof content.detailsJson === 'string',
    'task result must carry detailsJson',
  )
  let details
  try {
    details = JSON.parse(content.detailsJson)
  } catch {
    assert(false, 'task result detailsJson must be valid JSON')
  }
  assert(details.kind === 'job.started', `task result kind mismatch: ${JSON.stringify(details)}`)
  canonicalId(details.jobId, 'task result jobId')
  canonicalId(details.threadId, 'task result threadId')
  assert(
    typeof details.title === 'string' && details.title.trim().length > 0,
    `task result title missing: ${JSON.stringify(details)}`,
  )
  assertExactFields(details, ['kind', 'jobId', 'jobKind', 'threadId', 'title'], 'task result')
  assert(details.jobKind === 'SUBAGENT', `task result jobKind mismatch: ${JSON.stringify(details)}`)
  return details
}

/**
 * 提取 Thread Entry 中 kind=JOB_RESULT 的完成通知。
 *
 * `JOB_WAIT_REMINDER` 只提供等待状态，不属于完成通知。
 */
export function subagentResults(entries) {
  const results = []
  for (const entry of entries || []) {
    if (entryType(entry) !== 'NOTIFICATION') continue
    const payload = parseEntryPayload(entry)
    if (payload.kind !== 'JOB_RESULT' || payload.job?.kind !== 'SUBAGENT') continue
    assertExactFields(payload, ['notificationId', 'kind', 'sourceThreadId', 'job'], 'task notification')
    canonicalUuid(payload.notificationId, 'notificationId')
    canonicalId(payload.sourceThreadId, 'sourceThreadId')
    canonicalId(payload.job.childThreadId, 'job.childThreadId')
    results.push(payload)
  }
  return results
}

/**
 * 取第一条 JOB_RESULT 完成通知之后最后一条普通 assistant 消息，验证父 Thread 被自动唤醒续跑。
 */
export function subagentResumedAnswer(entries) {
  const list = entries || []
  const notificationIndex = list.findIndex((entry) => subagentResults([entry]).length > 0)
  if (notificationIndex < 0) return null
  return normalAssistantEntries(list.slice(notificationIndex + 1)).at(-1) || null
}

/**
 * 断言一个由 `task` 委派产生的子 Thread：执行父关系指回发起方，ROOT 只保存 settings。
 *
 * <p>执行父子关系是 Thread 行的不可变事实（`HarnessThreadDTO.parentThreadId`），不物化进 ROOT
 * payload；ROOT 只冻结初始 branch settings，历史是对话历史而不是运行树，因此这里拒绝任何额外的
 * ROOT 字段。
 */
export function delegatedChildFacts(parentThreadId, childSnapshot) {
  const thread = childSnapshot?.thread
  const parent = threadParentIdOf(thread)
  assert(
    parent === parentThreadId,
    `child thread parent ${JSON.stringify(parent)} != delegating parent ${JSON.stringify(parentThreadId)}`,
  )
  const entries = childSnapshot?.entries || []
  const root = entries[0]
  assert(entryType(root) === 'ROOT', safeDiagnosticJson(entries))
  const payload = parseEntryPayload(root)
  assertExactFields(payload, ['settings'], 'child ROOT payload')
  return { parentThreadId: parent, rootSettings: payload.settings }
}

/**
 * 把 Thread Entry 压成可读诊断摘要（类型 / role / tool 名 / assistant 错误码 / 文本前缀）。
 *
 * <p>real case 的 cleanup 会删除测试会话，失败时只剩 artifacts；没有这份摘要就只能看到空数组，
 * 无法区分「模型没调用工具」与「产品没有记录回执」。
 */
export function summarizeThreadHistory(entries) {
  return (entries || []).map((entry) => {
    const summary = { entryId: entry?.entryId ?? null, entryType: entryType(entry) }
    let payload
    try {
      payload = parseEntryPayload(entry)
    } catch (error) {
      summary.invalidPayload = String(error?.message || error)
      return summary
    }
    if (payload.message) {
      summary.role = payload.message.role ?? null
      summary.contents = (payload.message.contents || []).map((content) => ({
        type: content?.type ?? null,
        toolName: content?.toolName ?? null,
        rendererKey: content?.rendererKey ?? null,
        error: typeof content?.error === 'boolean' ? content.error : null,
        text: typeof content?.text === 'string' ? content.text.slice(0, 400) : null,
        nestedTypes: (content?.contents || []).map((nested) => nested?.type ?? null),
      }))
    }
    if (payload.error) {
      summary.errorCode = payload.error.code ?? null
      summary.errorMessage = typeof payload.error.message === 'string'
        ? payload.error.message.slice(0, 400)
        : null
    }
    if (payload.retryAt) summary.retryAt = payload.retryAt
    if (payload.outcome) summary.outcome = payload.outcome
    if (payload.reason) summary.reason = payload.reason
    return summary
  })
}

/** 失败前抓取 Thread 诊断；best-effort，绝不覆盖原始失败。 */
async function captureThreadFailureDiagnostics(ctx, threadId, label, extra = {}) {
  if (!threadId) return
  try {
    const snapshot = await getThreadSnapshot(ctx, threadId)
    ctx.writeArtifact(
      `${label}-failure.json`,
      JSON.stringify(
        sanitizeArtifact({
          ...extra,
          thread: snapshot.thread,
          entries: summarizeThreadHistory(snapshot.entries || []),
          toolInvocations: snapshot.toolInvocations,
          activeAssistantOutput: snapshot.activeAssistantOutput,
          generationFailures: snapshot.generationFailures,
          queuedCommands: snapshot.queuedCommands,
        }),
        null,
        2,
      ),
    )
  } catch (error) {
    try {
      ctx.writeArtifact(`${label}-failure.txt`, String(error?.message || error))
    } catch {
      // Both diagnostic paths are best-effort; the caller rethrows the case failure.
    }
  }
}

function normalAssistantEntries(entries) {
  return entries.filter((entry) => {
    if (entryType(entry) !== 'MESSAGE') return false
    return parseEntryPayload(entry).message?.role === 'ASSISTANT'
  })
}

function findUserEntryIndex(entries, marker) {
  return entries.findIndex((entry) => {
    if (entryType(entry) !== 'MESSAGE') return false
    const message = parseEntryPayload(entry).message
    if (message?.role !== 'USER' || !Array.isArray(message.contents)) return false
    return message.contents.some(
      (content) => content?.type === 'text' && String(content.text || '').includes(marker),
    )
  })
}

function messageText(entry) {
  const payload = parseEntryPayload(entry)
  return (payload.message?.contents || [])
    .filter((content) => content?.type === 'text')
    .map((content) => String(content.text || ''))
    .join('\n')
}

function parseEntryPayload(entry) {
  try {
    const payload = entry?.payload ?? {}
    assert(
      payload && typeof payload === 'object' && !Array.isArray(payload),
      `expected entry payload object: ${safeDiagnosticJson(entry)}`,
    )
    return payload
  } catch (error) {
    throw new Error(`invalid entry payload for ${entry?.entryId}: ${error.message}`)
  }
}
