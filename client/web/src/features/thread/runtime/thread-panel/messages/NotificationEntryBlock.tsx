import { JobReceiptCard } from './JobReceiptCard'
import { SystemMessageCard } from '@/features/thread/runtime/thread-panel/messages/SystemMessageCard'
import type {
  EntryEventDialogueMessage,
  EntryNotification,
} from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { useI18n } from '@/shared/i18n'
import './notification-entry.css'

/**
 * 系统通知卡片：全宽淡色，无图标列与左缩进，与压缩摘要共用系统消息外壳。
 *
 * <p>JOB_RESULT 交给专属的回执信息卡；TASK_BUDGET 只由结构化步数生成当前语言文案；
 * 未知或缺失结构化内容的通知只作为普通系统文本，不假定为子代理结果。
 */
export function NotificationEntryBlock({
  message,
  notification,
}: {
  message: EntryEventDialogueMessage
  notification: EntryNotification
}) {
  const { t } = useI18n()
  if (notification.kind === 'JOB_RESULT' && notification.job) {
    return <JobReceiptCard job={notification.job} messageId={message.id} />
  }
  const text = notification.kind === 'TASK_BUDGET' && notification.budget
    ? t('ai.runtime.notification.entry.taskBudget', {
      used: notification.budget.used,
      budget: notification.budget.budget,
    })
    : message.text || t('ai.runtime.notification.entry.emptyText')
  return (
    <SystemMessageCard
      className="thread-notification"
      data-entry-kind="notification"
      data-notification-kind={notification.kind}
      title={message.title}
    >
      <div className="thread-notification-body thread-notification-text">{text}</div>
    </SystemMessageCard>
  )
}
