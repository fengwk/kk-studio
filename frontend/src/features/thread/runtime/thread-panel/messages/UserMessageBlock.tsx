import type { TextDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { ResourceAttachmentChip } from '@/features/thread/runtime/thread-panel/messages/ResourceAttachmentChip'
import { LocalHistorySummaryBlock } from '@/features/thread/runtime/thread-panel/messages/LocalHistorySummaryBlock'
import { TempAttachmentChip } from './TempAttachmentChip'
import './resource-attachments.css'

/** 全宽的 user 内容块（角色由表面样式区分，不显示标题）。 */
export function UserMessageBlock({ message }: { message: TextDialogueMessage }) {
  return (
    <section className="thread-block thread-block-user">
      {(message.contents ?? [{ type: 'text', text: message.text }]).map((content, index) =>
        content.type === 'text' ? (
          content.text ? <div className="thread-block-body" key={index}>{content.text}</div> : null
        ) : (
          <div className="thread-user-attachments" key={index}>
            {content.attachment.tempReceiptId
              ? <TempAttachmentChip key={content.attachment.tempReceiptId} name={content.attachment.name} receiptId={content.attachment.tempReceiptId} />
              : <ResourceAttachmentChip attachment={content.attachment} />}
          </div>
        ),
      )}
      {message.localHistory ? <LocalHistorySummaryBlock summary={message.localHistory} /> : null}
    </section>
  )
}
