import { Coins, GitBranchPlus, MessageSquarePlus } from 'lucide-react'
import { useEntryCutActions } from '@/features/thread/runtime/thread-panel/entry-branch-context'
import { IconButton } from '@/shared/ui/controls/IconButton'
import type { MetaDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { formatUsageDetails } from '@/features/thread/runtime/thread-panel/thread-status-format'
import { useI18n } from '@/shared/i18n'
import '@/features/thread/runtime/thread-panel/messages/meta-message-block.css'

/**
 * 用量行：回合页脚或压缩分支里的单次模型调用。
 *
 * 当消息绑定到真正的 TURN_END（`endEntryId` 非空）时，它是一次已关闭回合的 footer。
 * 缺失用量不显示占位，保留步骤身份与分支按钮。
 *
 * 截断的可见摘要由 `message.text` 承载；hover 明细直接由该回合的真实 `turnUsage`
 * 事实生成完整数字与全称字段（与 Footer 共用同一格式化），不复述紧凑缩写图例；
 * 没有 usage 事实时不生成任何读数。
 */
export function MetaMessageBlock({ message }: { message: MetaDialogueMessage }) {
  const { t } = useI18n()
  const actions = useEntryCutActions()
  const title = message.turnUsage != null
    ? formatUsageDetails(message.turnUsage, t)
    : undefined
  const text = [message.stepLabel, message.text].filter(Boolean).join(' · ')
  const endEntryId = message.endEntryId ?? null
  const branchLabel = t('ai.runtime.branch.fromHistory')
  const forkLabel = t('ai.chat.branch.forkSession')
  return (
    <section
      className={`thread-block thread-block-meta kind-${message.kind}`}
      data-meta-kind={message.kind}
      data-turn-end={message.endEntryId ?? undefined}
    >
      <div className="thread-meta-row">
        {text && <span className="thread-meta-icon" aria-hidden="true">
          <Coins />
        </span>}
        <div className="thread-block-body thread-meta-text" title={title}>
          {text}
        </div>
        {endEntryId != null && actions && <>
          <IconButton className="thread-meta-branch-btn" label={branchLabel} title={branchLabel}
            onClick={() => actions.branch(endEntryId)}>
            <GitBranchPlus aria-hidden="true" />
          </IconButton>
          <IconButton className="thread-meta-branch-btn" label={forkLabel} title={forkLabel}
            onClick={() => actions.fork(endEntryId)}>
            <MessageSquarePlus aria-hidden="true" />
          </IconButton>
        </>}
      </div>
    </section>
  )
}
