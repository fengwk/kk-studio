import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Package, Pencil, RefreshCw, Trash2 } from 'lucide-react'
import { ResourceEmptyState } from '@/shared/ui/cards/ResourceEmptyState'
import { skillPackagesQuery } from '@/shared/api/catalog-queries'
import { skillPackageService } from '@/shared/api/skill-package-service'
import type { SkillPackageDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { includesSearch } from '@/shared/lib/search-utils'
import { ResourceCard, type ResourceCardMetaRow } from '@/shared/ui/cards/ResourceCard'
import { ResourceGrid } from '@/shared/ui/cards/ResourceGrid'
import { ResourcePageLayout } from '@/shared/ui/cards/ResourcePageLayout'
import { Button } from '@/shared/ui/controls/Button'
import { Mono } from '@/shared/ui/data/Mono'
import { skillErrorMessage } from './skill-library-errors'
import { SkillRemovalDialog } from './SkillRemovalDialog'
import { SkillPackageDialog } from './SkillPackageDialog'

export function SkillsPage() {
  const { t } = useI18n()
  const client = useQueryClient()
  const packages = useQuery(skillPackagesQuery)
  const [search, setSearch] = useState('')
  const [editor, setEditor] = useState<{ repository?: SkillPackageDTO; autoPreview?: boolean } | null>(null)
  const [removal, setRemoval] = useState<SkillPackageDTO | null>(null)
  const [deleting, setDeleting] = useState<string | null>(null)
  const [error, setError] = useState<Error | null>(null)
  const items = packages.data ?? []
  const matched = items.filter(item => [item.name, item.repository, item.description].some(value => includesSearch(value, search)))

  async function remove(repository: SkillPackageDTO) {
    setDeleting(repository.id)
    setError(null)
    try {
      await skillPackageService.remove(repository)
    } catch (failure) {
      setError(new Error(skillErrorMessage(failure, 'ai.common.operationFailed')))
    } finally {
      setRemoval(null)
      setDeleting(null)
      void client.invalidateQueries({ queryKey: queryKeys.skillPackages.list })
    }
  }

  const add = () => { setError(null); setEditor({}) }
  return <ResourcePageLayout
    title={t('settings.sections.skills')}
    total={items.length}
    matched={matched.length}
    search={search}
    onSearchChange={setSearch}
    busy={packages.isPending}
    error={packages.error}
    showStaleList={packages.isRefetchError}
    mutationError={error}
    onRetry={() => void packages.refetch()}
    create={{ label: t('skills.add'), onClick: add }}
    content={items.length === 0
      ? <ResourceEmptyState icon={Package} title={t('skills.empty')} description={t('skills.emptyHint')} action={t('skills.add')} onCreate={add} />
      : <ResourceGrid>
        {matched.map(repository => {
          const name = repository.name
          const meta: ResourceCardMetaRow[] = [
            [t('skills.branch'), repository.branch],
            [t('skills.commit'), <Mono title={repository.commitId}>{repository.commitId.slice(0, 7)}</Mono>],
          ]
          if (repository.accessToken.configured) meta.push([t('skills.token'), t('skills.tokenConfigured')])
          meta.push({ label: t('skills.patterns'), tags: repository.includePatterns })
          if (repository.envKeys.length) meta.push({ label: t('skills.env'), tags: repository.envKeys })
          return <ResourceCard key={repository.id} icon={<Package />} title={name} subtitle={repository.repository} meta={meta}
            actions={<>
              <Button variant="secondary" size="compact" aria-label={t('skills.checkLabel', { name })}
                onClick={() => setEditor({ repository, autoPreview: true })}>
                <RefreshCw aria-hidden="true" />{t('skills.check')}
              </Button>
              <Button variant="secondary" size="compact" aria-label={t('skills.editLabel', { name })}
                onClick={() => setEditor({ repository })}>
                <Pencil aria-hidden="true" />{t('skills.edit')}
              </Button>
              <Button variant="secondary" size="compact" danger aria-label={t('skills.deleteLabel', { name })}
                disabled={deleting !== null}
                onClick={() => setRemoval(repository)}>
                <Trash2 aria-hidden="true" />{t('skills.delete')}
              </Button>
            </>} />
        })}
      </ResourceGrid>}
  >
    {editor && <SkillPackageDialog repository={editor.repository} autoPreview={editor.autoPreview}
      title={editor.repository
        ? t(editor.autoPreview ? 'skills.checkLabel' : 'skills.editLabel', { name: editor.repository.name })
        : t('skills.add')}
      onClose={() => setEditor(null)} />}
    {removal && <SkillRemovalDialog title={t('skills.deleteLabel', { name: removal.name })}
      pending={deleting !== null} onConfirm={() => void remove(removal)} onClose={() => setRemoval(null)} />}
  </ResourcePageLayout>
}
