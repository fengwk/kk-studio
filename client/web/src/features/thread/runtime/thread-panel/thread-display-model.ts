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
  models,
  agentDefaultLabel,
}: {
  activeTurn: boolean
  threadSettings: HarnessBranchSettingsDTO | null | undefined
  draft: BranchDraft | null | undefined
  selectedAgent: ThreadAgentOption | null | undefined
  models: readonly ThreadComposerModelOption[]
  agentDefaultLabel: string
}): ThreadDisplayModel {
  const branch = branchDisplay(threadSettings, agentDefaultLabel)
  if (activeTurn) {
    return branch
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
      : execution.modelName
    const variant = builtin?.variant ?? local?.effort ?? null
    const modelLabel = formatModelLabel(
      modelName ?? (execution.driver === 'local' ? agentDefaultLabel : null),
      variant,
    )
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
      : models.find((model) => model.id === selectedAgent.defaultModelId)
    const modelName = defaultModel?.name ?? null
    const variant = selectedAgent.variant?.trim() || defaultModel?.config?.defaultVariant || null
    return {
      driver: selectedAgent.driver,
      overrideActive: false,
      modelLabel: formatModelLabel(modelName, variant),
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
