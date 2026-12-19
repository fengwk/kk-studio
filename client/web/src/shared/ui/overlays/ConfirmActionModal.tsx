import { Archive, RefreshCw, Trash2 } from 'lucide-react'
import { Button } from '@/shared/ui/controls/Button'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import type { ConfirmModalState } from '@/shared/ui/overlays/confirm-modal'
import { useI18n } from '@/shared/i18n'
import './ConfirmActionModal.css'

/**
 * 通用确认弹窗。焦点管理、Escape、遮罩关闭与 pending 守卫统一由 Dialog 提供。
 */
export function ConfirmActionModal({
  modal,
  pending,
  confirmDisabled,
  error,
  onClose,
  className,
  cancelLabel,
}: {
  modal: ConfirmModalState | null
  pending: boolean
  confirmDisabled?: boolean
  error?: string | null
  onClose: () => void
  className?: string
  cancelLabel?: string
}) {
  const { t } = useI18n()
  if (!modal) {
    return null
  }
  const displayError = error ?? modal.error
  const Icon = modal.icon === 'archive' ? Archive : modal.icon === 'refresh' ? RefreshCw : Trash2

  return (
    <Dialog
      role="alertdialog"
      className={['confirm-modal-card', className].filter(Boolean).join(' ')}
      ariaLabel={modal.title}
      title={modal.title}
      pending={pending}
      onClose={onClose}
    >
      <div className="modal-body confirm-modal-body">
        <div className={`confirm-modal-icon ${modal.tone === 'danger' ? 'danger' : ''}`} aria-hidden="true">
          <Icon />
        </div>
        <p className="confirm-modal-description">{modal.description}</p>
        {displayError ? (
          <p className="field-error confirm-modal-error" role="alert">
            {displayError}
          </p>
        ) : null}
      </div>
      <div className="modal-footer">
        <Button
          variant="secondary"
          data-autofocus
          onClick={onClose}
          disabled={pending}
        >
          {cancelLabel ?? t('shared.cancel')}
        </Button>
        <Button
          variant="primary"
          danger={modal.tone === 'danger'}
          onClick={modal.onConfirm}
          disabled={confirmDisabled}
          loading={pending}
        >
          {modal.confirmLabel ?? t('shared.confirm')}
        </Button>
      </div>
    </Dialog>
  )
}
