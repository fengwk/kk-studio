import { useLayoutEffect, useRef, type ReactNode } from 'react'
import { ThreadWorkingStatus } from '@/features/thread/runtime/thread-panel/ThreadWorkingStatus'
import type {
  DialogueContent,
  QueuedThreadMessage,
} from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import type { QueuedCustomMessage } from '@/features/thread/runtime/state/queued-custom-messages'
import { useI18n } from '@/shared/i18n'
import { ResourceAttachmentChip } from '@/features/thread/runtime/thread-panel/messages/ResourceAttachmentChip'
import { TempAttachmentChip } from '@/features/thread/runtime/thread-panel/messages/TempAttachmentChip'
import '@/features/thread/runtime/thread-panel/thread-widgets.css'

function renderQueuedContent(content: DialogueContent, index: number) {
  if (content.type === 'text') {
    return <span key={index}>{content.text}</span>
  }
  if (content.type === 'temp_file') {
    return <TempAttachmentChip key={`${content.receiptId}-${index}`} name={content.name} receiptId={content.receiptId} />
  }
  return <ResourceAttachmentChip key={index} attachment={content.attachment} />
}

/**
 * 对话 transcript 下方的小部件区域。
 *
 * Working 是固定单行状态盒；Queued 与自定义 widget 分别占用独立盒子。
 * 无 working / 排队 / 子组件时：不挂载，或挂载后由 CSS `:empty` 压成 0 高度
 * （子组件若全部 return null，DOM 为空，不会留下边框空隙）。
 */
export function ThreadWidgetStack({
  working,
  workingLabel,
  workingAction,
  workingDetails,
  animated = false,
  queuedMessages = [],
  queuedCustomMessages = [],
  children,
}: {
  working: boolean
  workingLabel?: string
  workingAction?: ReactNode
  workingDetails?: ReactNode
  animated?: boolean
  queuedMessages?: QueuedThreadMessage[]
  queuedCustomMessages?: QueuedCustomMessage[]
  children?: ReactNode
}) {
  const { t } = useI18n()
  const queueRef = useRef<HTMLOListElement>(null)
  const hasQueuedMessages = queuedMessages.length > 0
  const hasQueuedCustomMessages = queuedCustomMessages.length > 0
  const latestQueuedMessageId = queuedMessages.at(-1)?.idempotencyKey
  const showWorking = working

  useLayoutEffect(() => {
    const queue = queueRef.current
    if (latestQueuedMessageId && queue && queue.scrollHeight > queue.clientHeight) {
      queue.scrollTop = queue.scrollHeight
    }
  }, [latestQueuedMessageId])

  // 连 children 都没传时直接不挂载
  if (!showWorking && !hasQueuedMessages && !hasQueuedCustomMessages && children == null) {
    return null
  }

  return (
    <section className="thread-widget-stack" aria-label={t('ai.runtime.thread.widgetZone')}>
      <div className="thread-working-group"><ThreadWorkingStatus active={showWorking} label={workingLabel} animated={animated} action={workingAction} />{workingDetails}</div>
      {hasQueuedMessages ? (
        <ol
          ref={queueRef}
          className="thread-input-queue"
          aria-label={t('ai.runtime.thread.queue')}
        >
          {queuedMessages.map((message) => (
            <li key={message.idempotencyKey} className="thread-input-queue-item">
              <span className="thread-input-queue-label">{t('ai.runtime.thread.queued')}</span>
              <span className="thread-input-queue-content">
                {(message.contents ?? [{ type: 'text', text: message.text }]).map(renderQueuedContent)}
              </span>
            </li>
          ))}
        </ol>
      ) : null}
      {hasQueuedCustomMessages ? (
        <ol className="thread-input-queue" aria-label={t('ai.runtime.thread.queuedCustomMessage')}>
          {queuedCustomMessages.map((message) => (
            <li
              key={message.id}
              className="thread-input-queue-item thread-custom-message-queue-item"
              data-sequence={message.sequence}
            >
              <span className="thread-input-queue-label">
                {t('ai.runtime.thread.queuedCustomMessage')}
              </span>
              <span className="thread-input-queue-content">
                {(message.contents ?? [{ type: 'text', text: message.text }]).map(renderQueuedContent)}
              </span>
            </li>
          ))}
        </ol>
      ) : null}
      {children == null ? null : <div className="thread-widget-zone">{children}</div>}
    </section>
  )
}
