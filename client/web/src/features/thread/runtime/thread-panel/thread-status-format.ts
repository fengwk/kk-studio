import {
  calculateCacheHitRate,
  calculateDecodeTokensPerSecond,
  formatTurnUsageText,
} from '@/features/thread/runtime/thread-timeline/turn-usage-format'
import type { TurnUsage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { translate, type TranslationKey } from '@/shared/i18n'

/** 注入式翻译函数：默认使用全局 catalog，便于对格式化本身做确定性验证。 */
export type TranslateFn = (key: TranslationKey, values?: Record<string, string | number>) => string

/** Footer 唯一一行的分组分隔符（U+2223）；组内统计项由 formatTurnUsageText 使用 U+00B7。 */
export const FOOTER_SEGMENT_SEPARATOR = ' ∣ '

/**
 * Footer 展示所需的 Environment 身份。
 */
export interface EnvironmentStatusIdentity {
  environmentId: string
  environmentName?: string | null
}

interface ThreadStatusSegment {
  key: 'environment' | 'context' | 'usage'
  text: string
  title: string
}

export interface ThreadStatusModel {
  segments: ThreadStatusSegment[]
}

export interface ThreadStatusModelInput {
  /** Environment 身份；null 时只读展示 `未选择环境`。 */
  environment?: EnvironmentStatusIdentity | null
  /** 实时可用标记；false 时展示 unavailable 事实。 */
  environmentReady?: boolean
  /** 当前 root-to-head 累计 usage；null 表示 branch 上没有模型调用。 */
  branchUsage?: TurnUsage | null
  /** 当前模型上下文上限；null 表示模型或 Agent 已不存在。 */
  contextWindow?: number | null
}

/** 规范化空白占位字符串；对 null/undefined/'undefined'/'null'/'-' 返回 ""。 */
function clean(value?: string | null): string {
  const text = (value ?? '').trim()
  if (!text || text === '-' || text === 'undefined' || text === 'null') {
    return ''
  }
  return text
}

/** 由真实存在的 facts 构建稳定只读状态模型；缺失事实整段省略。 */
export function buildThreadStatusModel(
  input: ThreadStatusModelInput,
  t: TranslateFn = translate,
): ThreadStatusModel {
  const segments: ThreadStatusSegment[] = []
  const binding = input.environment
  const unavailable = input.environmentReady === false
  const environmentName = binding ? clean(binding.environmentName || (unavailable ? '' : binding.environmentId)) : ''
  if (environmentName) {
    segments.push({
      key: 'environment',
      text: unavailable
        ? t('ai.runtime.status.environmentUnavailableText', { name: environmentName })
        : t('ai.runtime.status.environmentText', { name: environmentName }),
      title: unavailable
        ? t('ai.runtime.status.environmentUnavailableTitle', { name: environmentName })
        : t('ai.runtime.status.environmentTitle', { name: environmentName }),
    })
  } else {
    const text = t(binding && unavailable ? 'ai.runtime.status.environmentMissingText' : 'ai.runtime.status.environmentNoneText')
    segments.push({
      key: 'environment',
      text,
      title: text,
    })
  }

  // 没有模型调用时不制造零值；只展示实际存在的累计事实。
  const usage = input.branchUsage
  if (!usage) return { segments }

  // 累计用量与回合摘要共用 U+00B7 统计项分隔；主行保持紧凑，hover 给完整数字与全称明细。
  const text = formatTurnUsageText({ ...usage, contextWindow: input.contextWindow ?? null } as TurnUsage, t)
  const title = formatUsageDetails(usage, t)
  if (text) segments.push({ key: 'usage', text, title })
  else if (title) segments[segments.length - 1].title += `\n${title}`

  return { segments }
}

/**
 * 用量 hover 读数：完整数字 + 全称字段（含推理），不带冗余的累计标题；
 * 无可用定价/无测速样本时省略，绝不伪造成 $0。
 *
 * Footer 的累计用量与回合 footer 的单回合用量共用同一份详情格式化：调用方必须
 * 传入真实存在的 usage facts（缺失时不得调用，避免伪造读数）。
 */
export function formatUsageDetails(usage: TurnUsage, t: TranslateFn): string {
  const parts: string[] = []
  const fields = [['ai.footer.input', usage.input], ['ai.footer.output', usage.output], ['ai.footer.reasoning', usage.reasoning], ['ai.footer.read', usage.cacheRead], ['ai.footer.write', usage.cacheWrite], ['ai.footer.context', usage.contextInputTokens]] as const
  for (const [key, value] of fields) if (value != null) parts.push(`${t(key)}: ${value}`)
  for (const cost of usage.costs ?? (usage.cost ? [usage.cost] : [])) parts.push(`${cost.currency} ${cost.amount} · ${t(cost.estimated ? 'ai.footer.estimated' : 'ai.footer.catalog')}`)
  const rate = calculateCacheHitRate(usage)
  if (rate != null) parts.push(`${t('ai.footer.cache')}: ${rate.toFixed(2)}%`)
  const speed = calculateDecodeTokensPerSecond(usage)
  if (speed != null) parts.push(`${speed} tok/s`)
  if (usage.missingSteps) parts.push(t('ai.footer.missing', { count: usage.missingSteps }))
  if (usage.excludesJobs) parts.push(t('ai.footer.excludesJobs'))
  return parts.join('\n')
}

/**
 * 格式化 Thread 运行状态（RUNNING / EXIT_PENDING / WAITING / IDLE）。
 */
export function formatThreadStatusLabel(
  status?: string | null,
  t: (key: TranslationKey) => string = translate,
): string {
  if (!status) {
    return ''
  }
  switch (status) {
    case 'RUNNING':
      return t('ai.runtime.thread.status.RUNNING')
    case 'EXIT_PENDING':
      return t('ai.runtime.thread.status.EXIT_PENDING')
    case 'WAITING':
      return t('ai.runtime.thread.status.WAITING')
    case 'IDLE':
      return t('ai.runtime.thread.status.IDLE')
    default:
      return status
  }
}

/** EXIT_PENDING 是“等待执行退出确认”的显式事实，不等同空闲或普通运行中。 */
export function isExitPendingStatus(status?: string | null): boolean {
  return status === 'EXIT_PENDING'
}

/** 所有非 IDLE 状态都仍有工作/待收敛事实；新增非空闲状态不得被误当空闲。 */
export function isThreadActiveStatus(status?: string | null): boolean {
  return status != null && status !== 'IDLE'
}
