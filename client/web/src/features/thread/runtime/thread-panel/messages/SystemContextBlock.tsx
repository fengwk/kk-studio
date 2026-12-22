import { useContext, useState } from 'react'
import { SYSTEM_SECTION_LABELS } from '@/shared/lib/system-section-labels'
import { useI18n } from '@/shared/i18n'
import type { EntryAuditMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { SystemSectionContext, type SystemSectionProps } from './system-section-context'
import './system-context.css'

export function SystemContextBlock({ message }: { message: EntryAuditMessage }) {
  const { t } = useI18n()
  const context = message.systemContext!
  const [open, setOpen] = useState(false)
  const label = (name: string) => {
    const key = SYSTEM_SECTION_LABELS[name as keyof typeof SYSTEM_SECTION_LABELS]
    return key ? t(`ai.context.${key}`) : name
  }
  const hidden = context.sections.length - 3
  const names = context.sections.slice(0, 3).map(section => label(section.name))
  const summary = [
    t('ai.footer.context'),
    context.baseline && t('ai.context.baseline'),
    ...names,
    hidden > 0 && `+${hidden}`,
    ...context.removedSections.map(name => `−${label(name)}`),
    (context.addedTools > 0 || context.removedTools > 0)
      && [
        t('ai.context.tools'),
        context.addedTools > 0 && `+${context.addedTools}`,
        context.removedTools > 0 && `−${context.removedTools}`,
      ].filter(Boolean).join(' '),
  ].filter(Boolean).join(' · ')
  return <details className="thread-system-context" onToggle={event => setOpen(event.currentTarget.open)}>
    <summary>{summary}</summary>
    {open && context.sections.map(section => <Section
      key={section.name}
      sessionId={context.sessionId}
      entryId={message.subjectEntryId!}
      name={section.name}
      label={label(section.name)}
      bytes={section.bytes}
    />)}
  </details>
}

function Section(props: SystemSectionProps) {
  const renderSection = useContext(SystemSectionContext)
  return renderSection?.(props) ?? null
}
