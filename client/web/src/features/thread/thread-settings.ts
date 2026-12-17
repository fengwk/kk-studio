import {
  createBuiltinExecution,
  getBuiltinModelSelection,
  isSameExecution,
} from '@/shared/api/contracts/ai-runtime'
import { asRecord } from '@/features/thread/runtime/thread-timeline/payload-json'
import type {
  AgentDTO,
  HarnessBranchSettingsDTO,
  HarnessExecutionSelectionDTO,
  HarnessThreadCommandDTO,
  HarnessThreadDTO,
  ModelConfigDTO,
  ModelDTO,
} from '@/shared/api/generated/contracts'

/**
 * 面板编辑的完整 branch target：持久化 branch settings 加上 Thread 级别的 YOLO runtime policy。
 */
export interface BranchDraft {
  agentName: string
  execution: HarnessExecutionSelectionDTO
  yoloEnabled: boolean
}

/** 从持久化的 Thread snapshot 初始化绑定面板 draft；子代理的 FOLLOW 不代表本地开关。 */
export function branchDraftFromThread(thread: HarnessThreadDTO): BranchDraft {
  return branchDraftFromBranchSettings(thread.branchSettings, thread.yoloEnabled)
}

/** Build the execution shown for a newly selected Agent from its catalog defaults. */
export function executionForAgent(
  agent: Pick<AgentDTO, 'driver'> & Partial<Pick<AgentDTO, 'defaultModelId' | 'variant' | 'model' | 'effort'>>,
  models: ReadonlyArray<Pick<ModelDTO, 'id' | 'name'> & { config?: Pick<ModelConfigDTO, 'defaultVariant'> }>,
): HarnessExecutionSelectionDTO {
  if (agent.driver === 'builtin') {
    const model = models.find(({ id }) => id === agent.defaultModelId)
    return model
      ? createBuiltinExecution(model.name, agent.variant?.trim() || model.config?.defaultVariant)
      : { driver: 'builtin', settings: {} }
  }
  if (agent.driver === 'local') {
    return {
      driver: 'local',
      settings: {
        ...(agent.model?.trim() ? { model: agent.model.trim() } : {}),
        ...(agent.effort?.trim() ? { effort: agent.effort.trim() } : {}),
      },
    }
  }
  return { driver: agent.driver, settings: {} }
}

export function branchDraftFromBranchSettings(
  settings: HarnessBranchSettingsDTO,
  yoloEnabled: boolean,
): BranchDraft {
  return {
    agentName: settings.agentName,
    execution: settings.execution,
    yoloEnabled,
  }
}

export function branchDraftsEqual(left: BranchDraft, right: BranchDraft): boolean {
  return left.agentName === right.agentName
    && isSameExecution(left.execution, right.execution)
    && left.yoloEnabled === right.yoloEnabled
}

/**
 * 通过按 sequence 顺序将 QUEUED SET_* command payload 应用到持久化 base，推算 pending branch target。
 */
export function projectPendingTarget(
  base: BranchDraft,
  queuedCommands: HarnessThreadCommandDTO[],
): BranchDraft {
  let projected: BranchDraft = {
    ...base,
  }
  const ordered = [...queuedCommands]
    .filter((command) => command.state === 'QUEUED' && command.type.startsWith('SET_'))
    .sort((left, right) => compareDecimalStrings(left.sequence, right.sequence))
  for (const command of ordered) {
    projected = applySettingCommand(projected, command)
  }
  return projected
}

function applySettingCommand(base: BranchDraft, command: HarnessThreadCommandDTO): BranchDraft {
  const payload = asRecord(command.payload)
  switch (command.type) {
    case 'SET_EXECUTION': {
      const execution = payload.execution
      if (execution && typeof execution === 'object' && !Array.isArray(execution)) {
        const record = execution as Record<string, unknown>
        const driver = typeof record.driver === 'string' ? record.driver : base.execution.driver
        if (driver === 'builtin') {
          const baseModel = getBuiltinModelSelection(base.execution)
          const baseModelName = baseModel?.modelName ?? ''
          const baseVariant = baseModel?.variant ?? null
          const settings = record.settings
          if (settings && typeof settings === 'object' && !Array.isArray(settings)) {
            const s = settings as Record<string, unknown>
            const modelName = typeof s.modelName === 'string' ? s.modelName : baseModelName
            const variant = typeof s.variant === 'string'
              ? s.variant
              : s.variant === null
                ? null
                : baseVariant
            return {
              ...base,
              execution: createBuiltinExecution(modelName, variant),
            }
          }
        } else {
          return {
            ...base,
            execution: {
              driver,
              settings: (record.settings && typeof record.settings === 'object' && !Array.isArray(record.settings))
                ? (record.settings as Record<string, unknown>)
                : base.execution.settings,
            },
          }
        }
      }
      return base
    }
    default:
      return base
  }
}

/** 用于 command sequence 排序的 canonical 十进制字符串比较。 */
export function compareDecimalStrings(left: string, right: string): number {
  const l = BigInt(left)
  const r = BigInt(right)
  return l < r ? -1 : l > r ? 1 : 0
}
