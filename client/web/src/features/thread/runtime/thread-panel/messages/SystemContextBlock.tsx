import { useContext, useState } from 'react'
import { useI18n } from '@/shared/i18n'
import type { EntryAuditMessage } from '../../thread-timeline/thread-timeline-types'
import { SystemSectionContext, type SystemSectionProps } from './system-section-context'
import './system-context.css'

export function SystemContextBlock({ message }: { message: EntryAuditMessage }) {
  const { t } = useI18n()
  const context = message.systemContext!
  const [open, setOpen] = useState(false)
  const label = (name: string) => {
    const known = { '1-role': 'role', '2-collaboration': 'collaboration', '3-kk-cli': 'cli', '4-skills': 'skills', '5-subagents': 'subagents', '6-host-rules': 'host', platform: 'platform' } as const
    const key = known[name as keyof typeof known]
    return key ? t(`ai.context.${key}`) : name
  }
  return <details className="thread-system-context" onToggle={event => setOpen(event.currentTarget.open)}>
    <summary>{t('ai.footer.context')} · {context.baseline ? t('ai.context.baseline') : ''} {context.sections.slice(0, 3).map(section => label(section.name)).join(' · ')}{context.sections.length > 3 ? ` +${context.sections.length - 3}` : ''}{context.removedSections.length ? ` · −${context.removedSections.map(label).join(', ')}` : ''}{context.addedTools || context.removedTools ? ` · ${t('ai.context.tools')} +${context.addedTools} −${context.removedTools}` : ''}</summary>
    {open && context.sections.map(section => <Section key={section.name} sessionId={context.sessionId} entryId={message.subjectEntryId!} name={section.name} label={label(section.name)} bytes={section.bytes} />)}
  </details>
}

function Section(props: SystemSectionProps) {
  const renderSection = useContext(SystemSectionContext)
  return renderSection?.(props) ?? null
}
