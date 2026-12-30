import type { MetaDialogueMessage, TurnUsage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { formatTurnUsageText } from '@/features/thread/runtime/thread-timeline/turn-usage-format'

/**
 * 生成用量行；回合页脚由 TURN_END 投影绑定，压缩分支也可显示单次调用用量。
 * 费用来自读取投影，本函数不做定价。
 */
export function createTurnUsageMetaMessage(
  entryId: string,
  usage: TurnUsage | null,
  createdAt: MetaDialogueMessage['createdAt'],
): MetaDialogueMessage {
  return {
    id: `meta-usage-entry-${entryId}`,
    role: 'meta',
    kind: 'turn_usage',
    subjectEntryId: entryId,
    text: usage == null ? '' : formatTurnUsageText(usage),
    ...(usage == null ? {} : { turnUsage: usage }),
    createdAt,
    status: 'done',
  }
}
