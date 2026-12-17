import type { ReactNode } from 'react'
import { Trash2 } from 'lucide-react'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { LabelledSwitch, type LabelledSwitchProps } from '@/shared/ui/controls/LabelledSwitch'
import './RepeatableItemCard.css'

export function RepeatableItemCard({ title, label, enable, removeLabel, onRemove, children }: {
  title: string
  label: string
  enable?: LabelledSwitchProps
  removeLabel: string
  onRemove: () => void
  children: ReactNode
}) {
  return <div role="group" aria-label={label} className="ui-repeatable-item-card">
    <div className="ui-repeatable-item-header">
      <span className="ui-repeatable-item-title">{title}</span>
      <div className="ui-repeatable-item-actions">
        {enable && <LabelledSwitch {...enable} />}
        <IconButton danger label={removeLabel} onClick={onRemove}><Trash2 size={16} /></IconButton>
      </div>
    </div>
    <div className="ui-repeatable-item-body" data-muted={enable?.checked === false || undefined}>
      {children}
    </div>
  </div>
}
