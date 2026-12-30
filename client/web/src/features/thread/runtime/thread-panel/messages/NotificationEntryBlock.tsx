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
 * <p>JOB_RESULT 交给专属的回执信息卡；JOB_WAIT_REMINDER 展示等待快照；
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
  const reminder = notification.kind === 'JOB_WAIT_REMINDER' ? notification.waitReminder : null
  const text = reminder
    ? t('ai.runtime.notification.entry.jobWaitReminder', { minutes: reminder.elapsedMinutes })
    : message.text || t('ai.runtime.notification.entry.emptyText')
  return (
    <SystemMessageCard
      className="thread-notification"
      data-entry-kind="notification"
      data-notification-kind={notification.kind}
      title={message.title}
    >
      <div className="thread-notification-body thread-notification-text">{text}</div>
      {reminder && <ul>
        {reminder.jobs.map((job) => <li key={job.id}>
          {t('ai.runtime.notification.entry.waitingJob', {
            title: job.title || job.id,
            minutes: job.elapsedMinutes,
          })}
        </li>)}
      </ul>}
    </SystemMessageCard>
  )
}
