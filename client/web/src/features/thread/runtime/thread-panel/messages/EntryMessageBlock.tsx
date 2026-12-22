import { CircleDot, FileWarning } from 'lucide-react'
import { CompactionEntryBlock } from '@/features/thread/runtime/thread-panel/messages/CompactionEntryBlock'
import { NotificationEntryBlock } from '@/features/thread/runtime/thread-panel/messages/NotificationEntryBlock'
import { SystemMessageCard } from '@/features/thread/runtime/thread-panel/messages/SystemMessageCard'
import type { EntryEventDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { SystemContextBlock } from '@/features/thread/runtime/thread-panel/messages/SystemContextBlock'

/**
 * 可复用的持久 Entry 审计块。它接收的是稳定的 timeline 契约，
 * 而不是 Harness DTO、controller 或 query state。
 */
export function EntryMessageBlock({ message }: { message: EntryEventDialogueMessage }) {
  if (message.kind === 'process_notice') return <div className="thread-process-notice">{message.title}</div>
  if (message.kind === 'system') return <SystemContextBlock message={message} />
  if (message.kind === 'compaction_separator') {
    // 保留段分隔线：说明以上历史已被摘要，不伪装成回合或对话消息。
    return (
      <div className="thread-compaction-separator" data-entry-kind="compaction_separator">
        <span>{message.text}</span>
      </div>
    )
  }
  if (message.kind === 'compaction') {
    return <CompactionEntryBlock message={message} fact={message.compaction} />
  }
  if (message.kind === 'notification') {
    return (
      <NotificationEntryBlock
        message={message}
        notification={message.notification}
      />
    )
  }
  if (message.kind === 'fork') {
    return (
      <SystemMessageCard
        className="thread-notification thread-fork-entry"
        data-entry-kind="fork"
        data-fork-mode={message.fork.mode}
        title={message.title}
      >
        <div className="thread-notification-body thread-notification-text">
          {message.text}
        </div>
      </SystemMessageCard>
    )
  }
  const singleLine = message.kind === 'root'
    || message.kind === 'settings_change'
    || message.kind === 'invalid_settings'
    || message.kind === 'empty_message'
  return (
    <section
      className={`thread-block thread-block-entry kind-${message.kind}${singleLine ? ' is-inline' : ''}`}
      data-entry-kind={message.kind}
    >
      <div className="thread-entry-row">
        <span className="thread-entry-icon" aria-hidden="true">
          <EntryIcon kind={message.kind} />
        </span>
        <div className="thread-entry-content">
          <div className="thread-entry-title" title={singleLine ? message.title : undefined}>{message.title}</div>
          {!singleLine && (
            <div className="thread-block-body thread-entry-text">{message.text}</div>
          )}
        </div>
      </div>
    </section>
  )
}

function EntryIcon({ kind }: { kind: EntryEventDialogueMessage['kind'] }) {
  if (kind === 'unsupported_message' || kind === 'unknown_entry') {
    return <FileWarning />
  }
  return <CircleDot />
}
