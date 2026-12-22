import { useState, type PropsWithChildren } from 'react'
import { useQuery } from '@tanstack/react-query'
import { ApiError } from '@/shared/api/client'
import { getSystemSection } from '@/shared/api/system-context-service'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { SystemSectionContext, type SystemSectionProps } from './thread-panel/messages/system-section-context'

export function SystemContextProvider({ children }: PropsWithChildren) {
  return <SystemSectionContext.Provider value={renderSection}>{children}</SystemSectionContext.Provider>
}
function renderSection(props: SystemSectionProps) { return <Section {...props} /> }

function Section({ sessionId, entryId, name, label, bytes }: SystemSectionProps) {
  const { t } = useI18n()
  const [open, setOpen] = useState(false)
  const query = useQuery({
    queryKey: ['system-context', sessionId, entryId, name],
    queryFn: ({ signal }) => getSystemSection(sessionId, entryId, name, signal),
    enabled: open,
    staleTime: Infinity,
    retry: false,
  })
  const forbidden = query.error instanceof ApiError && query.error.status === 403
  return <details onToggle={event => setOpen(event.currentTarget.open)}>
    <summary>{label} · {bytes < 1024 ? `${bytes} B` : `${(bytes / 1024).toFixed(1)} KB`}</summary>
    {open && (query.isPending
      ? <p role="status">{t('ai.context.loading')}</p>
      : forbidden
        ? <p>{t('ai.context.forbidden')}</p>
        : query.isError
          ? <p role="alert">
            {t('ai.context.failed')}{' '}
            <Button onClick={() => { void query.refetch() }}>{t('shared.retry')}</Button>
          </p>
          : <pre>{query.data.text}</pre>)}
  </details>
}
