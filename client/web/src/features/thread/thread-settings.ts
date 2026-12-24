import { isSameExecution } from '@/shared/api/contracts/ai-runtime'
import type {
  HarnessBranchSettingsDTO,
  HarnessExecutionSelectionDTO,
  HarnessThreadDTO,
} from '@/shared/api/generated/contracts'

/**
 * 面板编辑的完整 branch target：持久化 branch settings 加上 Thread 级别的 YOLO runtime policy。
 * execution 仅表示用户显式另选的模型；null 时由服务端按 Agent 当前默认模型解析实际生效模型。
 */
export interface BranchDraft {
  agentId: string
  execution: HarnessExecutionSelectionDTO | null
  yoloEnabled: boolean
}

/** 从持久化的 Thread snapshot 初始化绑定面板 draft；子代理的 FOLLOW 不代表本地开关。 */
export function branchDraftFromThread(thread: HarnessThreadDTO): BranchDraft {
  return branchDraftFromBranchSettings(thread.branchSettings, thread.yoloEnabled)
}

export function branchDraftFromBranchSettings(
  settings: HarnessBranchSettingsDTO,
  yoloEnabled: boolean,
): BranchDraft {
  return {
    agentId: settings.agentId,
    execution: settings.execution,
    yoloEnabled,
  }
}

export function branchDraftsEqual(left: BranchDraft, right: BranchDraft): boolean {
  return left.agentId === right.agentId
    && isSameExecution(left.execution, right.execution)
    && left.yoloEnabled === right.yoloEnabled
}
