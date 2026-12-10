import { getBuiltinModelSelection, getLocalModelSelection } from '@/shared/api/contracts/ai-runtime'
import type { HarnessExecutionSelectionDTO } from '@/shared/api/generated/contracts'

/** 组合逻辑名与 Variant 的展示标签；组没有组级 Variant，不伪造默认值。 */
export function formatModelLabel(
  modelName: string | null | undefined,
  variant?: string | null,
): string {
  const name = modelName?.trim() ?? ''
  const resolved = variant?.trim() ?? ''
  if (!name) {
    return resolved || 'unknown-model'
  }
  return resolved ? `${name} (${resolved})` : name
}

/** Builtin 显示模型与变体，Local 显示模型（或 Agent 默认值）与 effort，其它 Driver 显示未知模型。 */
export function formatExecutionModelLabel(
  execution: HarnessExecutionSelectionDTO,
  agentDefault: string,
): string {
  const builtin = getBuiltinModelSelection(execution)
  if (builtin) return formatModelLabel(builtin.modelName, builtin.variant)

  const local = getLocalModelSelection(execution)
  if (local) return formatModelLabel(local.model ?? agentDefault, local.effort)

  return formatModelLabel(null)
}
