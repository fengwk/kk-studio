import type {
  MetaDialogueMessage,
  TurnUsage,
} from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import type { SettingsSnapshot } from '@/features/thread/runtime/thread-timeline/entry-event-projection'

/**
 * 逐 turn 的投影上下文。Turn usage 不紧跟 Assistant：summary 先挂起，在相应
 * TURN_END 之后才投影为 TurnSummary；新 turn 开始时丢弃未关闭 turn 的残留。
 */
export interface EntryProjectionContext {
  stepContentIndex?: number
  stepStart?: Record<string, unknown>
  stepMetadata?: unknown
  /** 回复 MESSAGE 顶层 modelName：undefined 表示没有模型元数据，null 表示模型已删除。 */
  stepModelName?: string | null
  previousStepLabel?: string
  previousExecution?: string

  turnStartEntryId?: string
  /** 尚未进入模型回合的原生启动；TURN_START 写入同一输入的正式消息后退场。 */
  nativeLaunchEntryId?: string
  pendingTurnSummary: MetaDialogueMessage | null
  lastSettings: SettingsSnapshot | null
  pendingTurnUsage?: TurnUsage | null
  contextWindow?: number | null
}
