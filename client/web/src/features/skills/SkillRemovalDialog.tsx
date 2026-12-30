import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import './skills.css'

export function SkillRemovalDialog({ title, pending, onConfirm, onClose }: {
  title: string
  pending: boolean
  onConfirm: () => void
  onClose: () => void
}) {
  const { t } = useI18n()
  return <Dialog className="skill-removal-dialog modal-touch-target" role="alertdialog" title={title} pending={pending} onClose={onClose}>
    <div className="modal-body">
      <p className="modal-body-text">{t('skills.removal.description')}</p>
    </div>
    <div className="modal-footer">
      <Button variant="secondary" data-autofocus disabled={pending} onClick={onClose}>{t('shared.cancel')}</Button>
      <Button danger loading={pending} onClick={onConfirm}>{t('skills.removal.confirm')}</Button>
    </div>
  </Dialog>
}
