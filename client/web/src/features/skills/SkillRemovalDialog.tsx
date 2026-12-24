import type { SkillRemovalDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { Badge } from '@/shared/ui/data/Badge'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import './skills.css'

/** 删除技能会同时改动 Agent，因此逐项列出受影响的 Agent 后才允许确认。 */
export function SkillRemovalDialog({ title, removals, notice, pending, onConfirm, onClose }: {
  title: string
  removals: readonly SkillRemovalDTO[]
  notice?: string | null
  pending: boolean
  onConfirm: () => void
  onClose: () => void
}) {
  const { t } = useI18n()
  return <Dialog className="skill-removal-dialog modal-touch-target" role="alertdialog" title={title} pending={pending} onClose={onClose}>
    <div className="modal-body">
      <p className="modal-body-text">{t('skills.removal.description')}</p>
      {notice && <FieldError role="alert">{notice}</FieldError>}
      <ul className="skill-removal-list">
        {removals.map(removal => <li key={removal.skillId}>
          <strong>{removal.name}</strong>
          <span className="skill-removal-agents">
            {removal.agents.length === 0
              ? t('skills.removal.unused')
              : removal.agents.map(agent => <Badge key={agent.id}>{agent.name}</Badge>)}
          </span>
        </li>)}
      </ul>
    </div>
    <div className="modal-footer">
      <Button variant="secondary" data-autofocus disabled={pending} onClick={onClose}>{t('shared.cancel')}</Button>
      <Button danger loading={pending} onClick={onConfirm}>{t('skills.removal.confirm')}</Button>
    </div>
  </Dialog>
}
