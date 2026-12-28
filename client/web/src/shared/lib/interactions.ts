import type {
  InteractionApproval,
  InteractionDTO,
  InteractionInput,
  InteractionLocalApproval,
  InteractionLocalQuestion,
} from '@/shared/api/generated/contracts'

/**
 * 待处理条目的稳定身份：环境等待是聚合项，判别联合不为它声明调用主键，
 * 只能按 `(真实执行根, 冻结环境)` 去重，否则会把不同环境错误合并成一项。
 */
export function interactionIdentity(item: InteractionDTO): string {
  return item.type === 'ENVIRONMENT_WAIT'
    ? `environment:${item.rootThreadId}:${item.environmentId}`
    : `${item.type === 'LOCAL_QUESTION' ? 'local-question' : item.type === 'LOCAL_APPROVAL' ? 'local-approval' : 'invocation'}:${interactionActionId(item)}`
}

/** 可作答或审批的条目身份；环境等待没有回写身份。 */
export function interactionActionId(item: InteractionDTO): string | null {
  if (item.type === 'ENVIRONMENT_WAIT') return null
  return item.type === 'LOCAL_QUESTION' || item.type === 'LOCAL_APPROVAL' ? item.interactionId : item.toolInvocationId
}

type ManualInteraction =
  | InteractionInput
  | InteractionApproval
  | InteractionLocalQuestion
  | InteractionLocalApproval

/** 根面板仅显示可操作的人工等待；环境等待另在工具状态行呈现。 */
export function manualInteractions(
  items: InteractionDTO[],
): ManualInteraction[] {
  return items.filter((item): item is ManualInteraction => item.type !== 'ENVIRONMENT_WAIT')
}
