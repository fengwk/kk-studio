import { createPortal } from 'react-dom'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import './overlays.css'

/** 不移动焦点，让加载完成的 Dialog 能记录触发控件并在关闭时归还焦点。 */
export function DialogLoading({ label }: { label: string }) {
  return createPortal(
    <div className="modal-backdrop" role="presentation">
      <div className="modal-card">
        <LoadingIndicator label={label} />
      </div>
    </div>,
    document.body,
  )
}
