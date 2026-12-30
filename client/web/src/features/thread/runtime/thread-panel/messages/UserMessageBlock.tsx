import type { TextDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { ResourceAttachmentChip } from '@/features/thread/runtime/thread-panel/messages/ResourceAttachmentChip'
import { TempAttachmentChip } from './TempAttachmentChip'
import { ResourceUriText } from '@/shared/ui/markdown/ResourceUriText'
import './resource-attachments.css'

/** 全宽的 user 内容块（角色由表面样式区分，不显示标题）。 */
export function UserMessageBlock({ message }: { message: TextDialogueMessage }) {
  return (
    <section className="thread-block thread-block-user">
      {(message.contents ?? [{ type: 'text', text: message.text }]).map((content, index) => {
        if (content.type === 'text') {
          return content.text ? <div className="thread-block-body" key={index}><ResourceUriText text={content.text} /></div> : null
        }
        if (content.type === 'temp_file') {
          return (
            <div className="thread-user-attachments" key={index}>
              <TempAttachmentChip key={content.receiptId} name={content.name} receiptId={content.receiptId} />
            </div>
          )
        }
        return (
          <div className="thread-user-attachments" key={index}>
            <ResourceAttachmentChip attachment={content.attachment} />
          </div>
        )
      })}
    </section>
  )
}
