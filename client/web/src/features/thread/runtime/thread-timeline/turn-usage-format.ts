import type { TurnUsage, UsageCost } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { translate, type TranslationKey } from '@/shared/i18n'
import { formatCompactTokens } from '@/features/thread/runtime/thread-timeline/content-utils'
import {
  formatUsageCost,
  mergeUsageCost,
  normalizeUsageCost,
} from '@/features/thread/runtime/thread-timeline/usage-cost'

export { formatUsageCost } from '@/features/thread/runtime/thread-timeline/usage-cost'

function isNonNegativeSafeInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
}

/**
 * 两个可空非负安全整数相加；任一为 null 或非非负安全整数返回 null（最小未知传播）；
 * 相加后超出安全整数范围时发生溢出，返回 null（未知）。
 */
export function addNullableSafeInteger(
  a: number | null | undefined,
  b: number | null | undefined,
): number | null {
  if (a == null || b == null || !isNonNegativeSafeInteger(a) || !isNonNegativeSafeInteger(b)) {
    return null
  }
  const sum = a + b
  return Number.isSafeInteger(sum) ? sum : null
}

/** Per-field facts are independent: a missing usage object does not erase native context or cost. */
export function parseAssistantUsage(metadata: unknown, usageCost: unknown = null): TurnUsage | null {
  if (metadata == null) return null
  const meta = metadata != null && typeof metadata === 'object' ? metadata as Record<string, unknown> : {}
  const raw = meta.usage != null && typeof meta.usage === 'object' ? meta.usage as Record<string, unknown> : {}
  const native = meta.nativeStep != null && typeof meta.nativeStep === 'object' ? meta.nativeStep as Record<string, unknown> : {}
  const number = (value: unknown) => isNonNegativeSafeInteger(value) ? value : null
  const input = number(raw.inputTokens), output = number(raw.outputTokens)
  const cacheRead = number(raw.cacheReadTokens), cacheWrite = number(raw.cacheWriteTokens)
  const duration = number(meta.decodeDurationMillis)
  const reasoning = number(raw.reasoningTokens)
  const cost = normalizeUsageCost(usageCost)
  return {
    input, output, cacheRead, cacheWrite,
    reasoning: reasoning != null && output != null && reasoning <= output ? reasoning : null,
    providerTotal: number(raw.providerTotalTokens), cost,
    contextInputTokens: number(native.contextTokens) ?? (input != null && cacheRead != null && cacheWrite != null ? addNullableSafeInteger(addNullableSafeInteger(input, cacheRead), cacheWrite) : null),
    ...(number(native.contextWindow) == null ? {} : { contextWindow: number(native.contextWindow) }),
    decodeTokens: duration && output != null ? output : null,
    decodeDurationMillis: duration && output != null ? duration : null,
  }
}

/**
 * 估算缓存命中率：cacheRead / (input + cacheRead + cacheWrite)。
 * 返回未取整的百分数，展示层统一保留两位小数；任一输入未知或分母为 0 时返回 null，
 * 展示层在分母为 0 且已知时显示 0.00%，未知时省略。
 */
export function calculateCacheHitRate(usage: {
  input: number | null
  cacheRead: number | null
  cacheWrite: number | null
}): number | null {
  if (usage.input == null || usage.cacheRead == null || usage.cacheWrite == null) {
    return null
  }
  const denominator = usage.input + usage.cacheRead + usage.cacheWrite
  if (!Number.isSafeInteger(denominator) || denominator <= 0) {
    return null
  }
  return (usage.cacheRead / denominator) * 100
}

/**
 * 有效测速样本：decodeTokens 为有限非负 token、decodeDurationMillis 为有限正 duration。
 * 缺失、负数、NaN/Infinity 或 0 样本一律视为无效，绝不进入速率分子与分母。
 */
function isValidDecodeSample(sample: {
  decodeTokens?: number | null
  decodeDurationMillis?: number | null
}): sample is { decodeTokens: number; decodeDurationMillis: number } {
  return (
    sample.decodeTokens != null
    && Number.isFinite(sample.decodeTokens)
    && sample.decodeTokens >= 0
    && sample.decodeDurationMillis != null
    && Number.isFinite(sample.decodeDurationMillis)
    && sample.decodeDurationMillis > 0
  )
}

/**
 * 估算解码速率：decodeTokens * 1000 / decodeDurationMillis。
 * 仅在有效样本上计算，无样本返回 null；速率 >= 10 取整、< 10 保留 1 位小数。
 */
export function calculateDecodeTokensPerSecond(usage: {
  decodeTokens?: number | null
  decodeDurationMillis?: number | null
}): number | null {
  if (!isValidDecodeSample(usage)) {
    return null
  }
  const rate = (usage.decodeTokens * 1000) / usage.decodeDurationMillis
  return rate >= 10 ? Math.round(rate) : Math.round(rate * 10) / 10
}

/**
 * 累加 TurnUsage 共享函数。
 * next 为 null 时原样返回；current 为 null 时返回 next；否则调用 mergeTurnUsage。
 */
export function accumulateTurnUsage(
  current: TurnUsage | null,
  next: TurnUsage | null,
): TurnUsage | null {
  if (next == null) {
    return current
  }
  return current == null ? next : mergeTurnUsage(current, next)
}

/**
 * 合并同一 Turn 或 branch 内多个 ASSISTANT 调用的 Usage。
 * 消耗累加已知部分；两者均未知时为 null，safe integer 溢出变未知；
 * known reasoning <= output 一致校验，非法不得真 0；
 * 费用按精确十进制按币种求和，缺失项不抹去已知部分；最新一次调用上下文覆盖
 * contextInputTokens；测速样本仅累加有效样本分子与分母。
 */
export function mergeTurnUsage(existing: TurnUsage, next: TurnUsage): TurnUsage {
  const sum = (left: number | null, right: number | null) => left == null ? right : right == null ? left : addNullableSafeInteger(left, right)
  const input = sum(existing.input, next.input)
  const output = sum(existing.output, next.output)
  const cacheRead = sum(existing.cacheRead, next.cacheRead)
  const cacheWrite = sum(existing.cacheWrite, next.cacheWrite)

  let reasoning = sum(existing.reasoning, next.reasoning)
  if (reasoning != null && output != null && reasoning > output) {
    reasoning = null
  }

  const providerTotal = sum(existing.providerTotal, next.providerTotal)
  const costs: UsageCost[] = []
  for (const item of [...(existing.costs ?? (existing.cost ? [existing.cost] : [])), ...(next.costs ?? (next.cost ? [next.cost] : []))]) {
    const index = costs.findIndex(cost => cost.currency === item.currency)
    if (index < 0) costs.push(item)
    else costs[index] = mergeUsageCost(costs[index], item)!
  }
  const cost = costs.length === 1 ? costs[0] : null
  const contextInputTokens =
    next.contextInputTokens !== undefined
      ? next.contextInputTokens
      : (existing.contextInputTokens ?? null)

  let decodeTokens: number | null = null
  let decodeDurationMillis: number | null = null

  if (isValidDecodeSample(existing) && isValidDecodeSample(next)) {
    const tokensSum = existing.decodeTokens + next.decodeTokens
    const durationSum = existing.decodeDurationMillis + next.decodeDurationMillis
    if (
      isNonNegativeSafeInteger(tokensSum)
      && Number.isSafeInteger(durationSum)
      && durationSum > 0
    ) {
      decodeTokens = tokensSum
      decodeDurationMillis = durationSum
    } else {
      decodeTokens = null
      decodeDurationMillis = null
    }
  } else if (isValidDecodeSample(existing)) {
    decodeTokens = existing.decodeTokens
    decodeDurationMillis = existing.decodeDurationMillis
  } else if (isValidDecodeSample(next)) {
    decodeTokens = next.decodeTokens
    decodeDurationMillis = next.decodeDurationMillis
  }

  return {
    input,
    output,
    cacheRead,
    cacheWrite,
    reasoning,
    providerTotal,
    cost,
    decodeTokens,
    decodeDurationMillis,
    contextInputTokens,
    contextWindow: next.contextWindow,
    costs,
    missingSteps: (existing.missingSteps ?? 0) + (next.missingSteps ?? 0),
    excludesJobs: existing.excludesJobs || next.excludesJobs,
  }
}

/** Compact metrics in display order; unknown fields are omitted, genuine zero is retained. */
export function formatTurnUsageText(
  usage: {
    input: number | null
    output: number | null
    cacheRead: number | null
    cacheWrite: number | null
    cost: UsageCost | null
    decodeTokens?: number | null
    decodeDurationMillis?: number | null
  },
  t: (key: TranslationKey) => string = translate,
): string {
  const parts: string[] = []
  if (usage.input != null) parts.push(`↑${formatCompactTokens(usage.input)}`)
  if (usage.output != null) parts.push(`↓${formatCompactTokens(usage.output)}`)
  const rate = calculateCacheHitRate(usage)
  if (rate != null || (usage.input === 0 && usage.cacheRead === 0 && usage.cacheWrite === 0)) parts.push(`${t('ai.footer.cache')} ${(rate ?? 0).toFixed(2)}%`)
  const facts = usage as TurnUsage
  for (const cost of facts.costs ?? (usage.cost ? [usage.cost] : [])) {
    const text = formatUsageCost(cost)
    if (text) parts.push(text)
  }
  const speed = calculateDecodeTokensPerSecond(usage)
  if (speed != null) parts.push(`${speed} tok/s`)
  if (facts.contextInputTokens != null) parts.push(`${t('ai.footer.context')} ${facts.contextWindow ? `${(facts.contextInputTokens / facts.contextWindow * 100).toFixed(0)}%` : formatCompactTokens(facts.contextInputTokens)}`)
  if (facts.excludesJobs) parts.push(t('ai.footer.excludesJobs'))
  return parts.join(' · ')
}
