import './resource-page.css'
import { Plus } from 'lucide-react'
import { PageHeading } from '@/shared/ui/layout/PageHeading'
import type { ReactNode } from 'react'
import { ResourceCardSkeleton } from '@/shared/ui/cards/ResourceCardSkeleton'
import { Button } from '@/shared/ui/controls/Button'
import { SearchField } from '@/shared/ui/controls/SearchField'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { toUserFacingErrorMessage } from '@/shared/lib/user-facing-error'
import { useI18n } from '@/shared/i18n'

/** Shared resource-page shell for search, loading/error states, and content. */
export function ResourcePageLayout({
  title, total, matched, create,
  search,
  onSearchChange,
  busy,
  error,
  mutationError,
  onRetry,
  showStaleList = false,
  content,
  children,
}: {
  title: string
  create?: { label: string; onClick: () => void }
  total: number
  matched: number
  search: string
  onSearchChange: (value: string) => void
  busy: boolean
  error: unknown
  mutationError: Error | null
  onRetry?: () => void
  showStaleList?: boolean
  content: ReactNode
  children?: ReactNode
}) {
  const { t } = useI18n()
  const showInventory = !busy && (!error || showStaleList)

  return (
    <section className="screen active resource-page">
      <PageHeading title={title} count={showInventory ? total : undefined}>
        {showInventory && (total > 0 || search !== '') && <SearchField aria-label={t('shared.searchResources')} value={search} onChange={onSearchChange} />}
        {showInventory && total > 0 && create && <Button onClick={create.onClick}><Plus size={16} aria-hidden="true" />{create.label}</Button>}
      </PageHeading>
      <div className="screen-body resource-page-body">
        {busy && <ResourceCardSkeleton label={t('ai.common.loadingResources')} />}
        {Boolean(error) && (
          <StateBlock
            title={toUserFacingErrorMessage(error, 'ai.common.resourceLoadFailed')}
            tone="danger"
            action={
              onRetry ? (
                <Button size="compact" variant="secondary" onClick={onRetry}>
                  {t('shared.retry')}
                </Button>
              ) : undefined
            }
          />
        )}
        {mutationError && (
          <StateBlock
            title={mutationError.message || t('ai.common.operationFailed')}
            tone="danger"
          />
        )}
        {showInventory && (total > 0 && matched === 0
          ? <StateBlock title={t('shared.noSearchMatches')} action={<Button variant="secondary" onClick={() => onSearchChange('')}>{t('shared.clearSearch')}</Button>} />
          : content)}
      </div>
      {children}
    </section>
  )
}
