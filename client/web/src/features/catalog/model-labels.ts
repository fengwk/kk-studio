import { getBuiltinModelSelection, getLocalModelSelection } from '@/shared/api/contracts/ai-runtime'
import type {
  HarnessBranchSettingsDTO,
  HarnessExecutionSelectionDTO,
} from '@/shared/api/generated/contracts'
import { translate } from '@/shared/i18n'

/** 组合逻辑名与 Variant 的展示标签；组没有组级 Variant，不伪造默认值。空名称表示模型已删除。 */
export function formatModelLabel(
  modelName: string | null | undefined,
  variant?: string | null,
): string {
  const name = modelName?.trim() ?? ''
  if (!name) {
    return translate('ai.runtime.model.deleted')
  }
  const resolved = variant?.trim() ?? ''
  return resolved ? `${name} (${resolved})` : name
}

/** Builtin 显示另选模型名与变体，Local 显示模型（或 Agent 默认值）与 effort，其它 Driver 显示模型名或已删除。 */
export function formatExecutionModelLabel(
  execution: HarnessExecutionSelectionDTO,
  agentDefault: string,
): string {
  const builtin = getBuiltinModelSelection(execution)
  if (builtin) return formatModelLabel(execution.modelName, builtin.variant)

  const local = getLocalModelSelection(execution)
  if (local) return formatModelLabel(local.model ?? agentDefault, local.effort)

  return formatModelLabel(execution.modelName)
}

/** 当前生效模型：模型名与变体来自服务端投影；driver 为空表示 Agent 已删除且没有另选模型，不显示模型。 */
export function formatBranchModelLabel(
  settings: Pick<HarnessBranchSettingsDTO, 'driver' | 'modelName' | 'variant'>,
  agentDefault: string,
): string | null {
  if (settings.driver == null) return null
  if (settings.driver === 'local') {
    return formatModelLabel(settings.modelName ?? agentDefault, settings.variant)
  }
  return formatModelLabel(settings.modelName, settings.variant)
}
