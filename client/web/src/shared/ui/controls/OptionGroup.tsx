import { useId, type ReactNode } from 'react'
import { useI18n } from '@/shared/i18n'
import './OptionGroup.css'

export interface OptionGroupInfo {
  id: string
  label: string
  ready?: boolean | null
}

export function OptionGroup({ group, children, as: Tag = 'div' }: {
  group: OptionGroupInfo
  children: ReactNode
  as?: 'div' | 'li'
}) {
  const id = useId()
  const { t } = useI18n()
  return <Tag role="group" aria-labelledby={id}>
    <div id={id} className="ui-option-group-title">
      <span>{group.label}</span>
      {group.ready != null && <span
        role="img"
        aria-label={t(group.ready ? 'ai.catalog.group.online' : 'ai.catalog.form.environmentOffline')}
        className={`ui-option-group-status${group.ready ? ' is-online' : ''}`}
      >●</span>}
    </div>
    {children}
  </Tag>
}

