import { formatCompactTokens } from '@/features/thread/runtime/thread-timeline/content-utils'
import {
  calculateCacheHitRate,
  calculateDecodeTokensPerSecond,
  formatTurnUsageText,
} from '@/features/thread/runtime/thread-timeline/turn-usage-format'
import { formatUsageCost } from '@/features/thread/runtime/thread-timeline/usage-cost'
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
  contextWindow?: number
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

  // 没有模型调用时 token 累计是真实的 0；费用与测速没有样本，保持未知。
  const usage = input.branchUsage ?? NO_MODEL_CALL_USAGE

  // 上下文只使用最新调用的输入估计；缺失时不能用分支累计量替代。
  const contextWindow = positiveFinite(input.contextWindow)
  const usedContext = usage.contextInputTokens
  const hasContext = usedContext != null && Number.isFinite(usedContext) && usedContext >= 0
  if (contextWindow != null) {
    segments.push({
      key: 'context',
      text: t('ai.runtime.status.contextText', {
        used: hasContext ? formatContextTokens(usedContext) : t('ai.runtime.status.noData'),
        total: formatContextTokens(contextWindow),
      }),
      title: hasContext
        ? t('ai.runtime.status.contextUsageTitleKnown', {
          used: String(usedContext),
          total: String(contextWindow),
        })
        : t('ai.runtime.status.contextUsageTitleUnknown', {
          total: String(contextWindow),
        }),
    })
  }

  // 累计用量与回合摘要共用 U+00B7 统计项分隔；主行保持紧凑，hover 给完整数字与全称明细。
  segments.push({
    key: 'usage',
    text: formatTurnUsageText(usage, t),
    title: formatUsageDetails(usage, t),
  })

  return { segments }
}

/**
 * 用量 hover 读数：完整数字 + 全称字段（含推理），不带冗余的累计标题；
 * 无可用定价/无测速样本时如实标注未知，绝不伪造成 $0。
 *
 * Footer 的累计用量与回合 footer 的单回合用量共用同一份详情格式化：调用方必须
 * 传入真实存在的 usage facts（缺失时不得调用，避免伪造读数）。
 */
export function formatUsageDetails(usage: TurnUsage, t: TranslateFn): string {
  const cacheHitRate = calculateCacheHitRate(usage)
  const speed = calculateDecodeTokensPerSecond(usage)
  const noData = t('ai.runtime.status.noData')
  const cost = formatUsageCost(usage.cost)
  return [
    t('ai.runtime.status.usageTokensDetail', {
      input: usage.input != null ? String(usage.input) : noData,
      output: usage.output != null ? String(usage.output) : noData,
      reasoning: usage.reasoning != null ? String(usage.reasoning) : noData,
    }),
    t('ai.runtime.status.usageCacheDetail', {
      cacheRead: usage.cacheRead != null ? String(usage.cacheRead) : noData,
      cacheWrite: usage.cacheWrite != null ? String(usage.cacheWrite) : noData,
    }),
    t('ai.runtime.status.usageCostDetail', {
      cost: cost ?? noData,
      cache: cacheHitRate != null ? `${cacheHitRate.toFixed(2)}%` : noData,
      speed: `${speed ?? noData} tok/s`,
    }),
  ].join('\n')
}

const NO_MODEL_CALL_USAGE: TurnUsage = {
  input: 0,
  output: 0,
  cacheRead: 0,
  cacheWrite: 0,
  reasoning: null,
  providerTotal: null,
  cost: null,
}

function positiveFinite(value: number | undefined): number | null {
  return value != null && Number.isFinite(value) && value > 0 ? value : null
}

/** 上下文比例以大写 `K` 缩写千位（如 `11K/272K`），不足千位保持原数值不加后缀。 */
function formatContextTokens(count: number): string {
  const formatted = formatCompactTokens(count)
  return formatted.endsWith('k') ? `${formatted.slice(0, -1)}K` : formatted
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
