import { formatModelLabel } from '@/features/catalog'
import { getBuiltinModelSelection, getLocalModelSelection } from '@/shared/api/contracts/ai-runtime'
import type { HarnessBranchSettingsDTO } from '@/shared/api/generated/contracts'
import type { BranchDraft } from '@/features/thread/thread-settings'
import type {
  ThreadComposerModelOption,
  ThreadComposerModelSelection,
} from '@/features/thread/runtime/thread-panel/thread-composer-control-types'

/** 面板内 Agent 列表的统一形态：目录 Agent 与共享目录 Agent 的差异在此收口。 */
export interface ThreadAgentOption {
  id: string
  name: string
  driver: string
  environmentId: string | null
  environmentName: string | null
  environmentReady: boolean | null
  owned: boolean
  defaultModelId: string | null
  variant: string | null
  model: string | null
  effort: string | null
}

export interface ThreadDisplayModel {
  driver: string | null
  overrideActive: boolean
  modelLabel: string
  modelSelection: ThreadComposerModelSelection | null
  localModelSelection: { model: string | null; effort: string | null } | null
}

/**
 * 下一条消息实际使用的模型：运行中取当前分支事实；空闲时显式覆盖优先；
 * 未覆盖且沿用 Thread Agent 时取分支投影；否则取所选 Agent 的默认模型。
 */
export function resolveDisplayModel({
  activeTurn,
  threadSettings,
  draft,
  selectedAgent,
  selectedAgentResolved,
  models,
  agentDefaultLabel,
}: {
  activeTurn: boolean
  threadSettings: HarnessBranchSettingsDTO | null | undefined
  draft: BranchDraft | null | undefined
  selectedAgent: ThreadAgentOption | null | undefined
  /** 所选 Agent 的归属与目录事实是否已经读到。 */
  selectedAgentResolved: boolean
  /** null 表示模型目录尚未读到。 */
  models: readonly ThreadComposerModelOption[] | null
  agentDefaultLabel: string
}): ThreadDisplayModel {
  const branch = branchDisplay(threadSettings, agentDefaultLabel)
  if (activeTurn) {
    return branch
  }
  // 归属未知时既可能是共享 Agent，也可能缺少默认模型：此时不展示任何模型名。
  if (!selectedAgentResolved) {
    return { ...branch, modelLabel: '', modelSelection: null, localModelSelection: null }
  }
  if (draft?.execution != null && selectedAgent?.owned === true) {
    const execution = draft.execution
    const builtin = execution.driver === 'builtin' ? getBuiltinModelSelection(execution) : null
    const local = execution.driver === 'local' ? getLocalModelSelection(execution) : null
    const sameThreadAgent = draft.agentId === threadSettings?.agentId
    const modelName = execution.driver === 'local'
      ? local?.model
        ?? (sameThreadAgent ? threadSettings?.modelName ?? null : null)
        ?? (selectedAgent.model?.trim() || null)
      : models == null
        ? execution.modelName
        : models.find((model) => model.id === builtin?.modelId)?.name ?? null
    const variant = builtin?.variant ?? local?.effort ?? null
    const modelLabel = execution.driver === 'local'
      ? formatModelLabel(modelName ?? agentDefaultLabel, variant)
      : catalogModelLabel(modelName, variant, models)
    return {
      driver: execution.driver,
      overrideActive: true,
      modelLabel,
      modelSelection: execution.driver === 'builtin' && modelName != null
        ? { modelId: builtin?.modelId ?? null, modelName, variant }
        : null,
      localModelSelection: execution.driver === 'local'
        ? { model: modelName, effort: variant }
        : null,
    }
  }
  if (selectedAgent != null && !selectedAgent.owned) {
    if (selectedAgent.driver == null) {
      return { driver: null, overrideActive: false, modelLabel: '', modelSelection: null, localModelSelection: null }
    }
    return {
      driver: selectedAgent.driver,
      overrideActive: false,
      modelLabel: agentDefaultLabel,
      modelSelection: null,
      localModelSelection: null,
    }
  }
  if (draft != null && draft.agentId === threadSettings?.agentId && threadSettings?.execution == null) {
    return branch
  }
  if (selectedAgent == null) {
    return branch
  }
  if (selectedAgent.driver === 'builtin') {
    const defaultModel = selectedAgent.defaultModelId == null
      ? undefined
      : models?.find((model) => model.id === selectedAgent.defaultModelId)
    const modelName = defaultModel?.name ?? null
    const variant = selectedAgent.variant?.trim() || defaultModel?.config?.defaultVariant || null
    return {
      driver: selectedAgent.driver,
      overrideActive: false,
      modelLabel: catalogModelLabel(modelName, variant, models),
      modelSelection: modelName == null
        ? null
        : { modelId: defaultModel?.id ?? selectedAgent.defaultModelId, modelName, variant },
      localModelSelection: null,
    }
  }
  if (selectedAgent.driver === 'local') {
    const modelName = selectedAgent.model?.trim() || null
    const variant = selectedAgent.effort?.trim() || null
    return {
      driver: selectedAgent.driver,
      overrideActive: false,
      modelLabel: formatModelLabel(modelName ?? agentDefaultLabel, variant),
      modelSelection: null,
      localModelSelection: null,
    }
  }
  return {
    driver: selectedAgent.driver,
    overrideActive: false,
    modelLabel: formatModelLabel(null),
    modelSelection: null,
    localModelSelection: null,
  }
}

/** 目录尚未读到时，未知名称不能当作“模型已删除”。 */
function catalogModelLabel(
  modelName: string | null,
  variant: string | null,
  models: readonly ThreadComposerModelOption[] | null,
): string {
  return models == null && modelName == null ? '' : formatModelLabel(modelName, variant)
}

function branchDisplay(
  settings: HarnessBranchSettingsDTO | null | undefined,
  agentDefaultLabel: string,
): ThreadDisplayModel {
  if (settings == null) {
    return { driver: null, overrideActive: false, modelLabel: '', modelSelection: null, localModelSelection: null }
  }
  const driver = settings.driver
  if (driver == null) {
    return { driver: null, overrideActive: false, modelLabel: '', modelSelection: null, localModelSelection: null }
  }
  const modelName = settings.modelName ?? null
  const variant = settings.variant ?? null
  const modelLabel = formatModelLabel(modelName ?? (driver === 'local' ? agentDefaultLabel : null), variant)
  return {
    driver,
    overrideActive: false,
    modelLabel,
    modelSelection: driver === 'builtin' && modelName != null
      ? { modelId: null, modelName, variant }
      : null,
    localModelSelection: driver === 'local' ? { model: modelName, effort: variant } : null,
  }
}
