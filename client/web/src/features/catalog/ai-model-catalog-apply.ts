import type { ModelDraft } from '@/features/catalog/ai-console-types'
import type { ModelCatalogCandidateDTO } from '@/shared/api/generated/contracts'
import { clonePricingDraft } from '@/features/catalog/model-pricing-draft'

/**
 * 目录候选只写入可确认的参数：
 * - 明确 false 的能力是有效事实，不会被缺省值覆盖；
 * - 价格只在非空（完整受支持）时整体替换，避免“填一半价格”。
 * Provider、名称、Model ID、描述与模型预设保持不变。
 */
export function applyCatalogCandidate(
  draft: ModelDraft,
  candidate: ModelCatalogCandidateDTO,
): ModelDraft {
  const next: ModelDraft = { ...draft, pricingImportNotice: null }

  if (candidate.limit?.context != null) {
    next.contextWindow = String(candidate.limit.context)
  }
  if (candidate.limit?.input != null) {
    next.inputLimit = String(candidate.limit.input)
  }
  if (candidate.limit?.output != null) {
    next.maxOutputTokens = String(candidate.limit.output)
  }
  if (candidate.abilities?.tools != null) {
    next.tools = candidate.abilities.tools
  }
  if (candidate.abilities?.reasoning != null) {
    next.reasoning = candidate.abilities.reasoning
  }
  if (candidate.abilities?.inputModalities?.length) {
    next.inputModalities = [...candidate.abilities.inputModalities]
  }
  if (candidate.pricing) {
    next.pricing = clonePricingDraft(candidate.pricing)
    next.pricingImportNotice = candidate.supportIssues.length > 0
      ? { kind: 'excluded', supportIssues: [...candidate.supportIssues], pricing: candidate.pricing }
      : null
  } else {
    next.pricingImportNotice = {
      kind: 'unsupported',
      supportIssues: [...candidate.supportIssues],
      pricing: null,
    }
  }

  return next
}
