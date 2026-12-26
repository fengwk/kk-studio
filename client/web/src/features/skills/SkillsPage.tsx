import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Package, Pencil, RefreshCw, Trash2 } from 'lucide-react'
import { ResourceEmptyState } from '@/shared/ui/cards/ResourceEmptyState'
import { skillRepositoriesQuery } from '@/shared/api/catalog-queries'
import {
  confirmSkillRemovals,
  requiredSkillRemovals,
  skillLibraryService,
} from '@/shared/api/skill-library-service'
import type { SkillRemovalDTO, SkillRepositoryDTO } from '@/shared/api/generated/contracts'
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
import { SkillRepositoryDialog } from './SkillRepositoryDialog'

/** 仓库地址的 owner/name 部分；完整地址由卡片副标题展示。 */
function repositoryName(address: string): string {
  return address.replace(/\.git$/u, '').split('/').slice(-2).join('/')
}

export function SkillsPage() {
  const { t } = useI18n()
  const client = useQueryClient()
  const repositories = useQuery(skillRepositoriesQuery)
  const [search, setSearch] = useState('')
  const [editor, setEditor] = useState<{ repository?: SkillRepositoryDTO; autoPreview?: boolean } | null>(null)
  const [removal, setRemoval] = useState<{ repository: SkillRepositoryDTO; items: SkillRemovalDTO[]; changed: boolean } | null>(null)
  const [deleting, setDeleting] = useState<string | null>(null)
  const [error, setError] = useState<Error | null>(null)
  const items = repositories.data ?? []
  const matched = items.filter(item => includesSearch(item.repository, search)
    || item.skills.some(skill => includesSearch(skill.name, search)))

  /** 首次提交不带确认，由服务端给出权威的受影响清单；确认后按清单重试。 */
  async function remove(repository: SkillRepositoryDTO, confirmed: SkillRemovalDTO[] | null) {
    setDeleting(repository.id)
    setError(null)
    try {
      await skillLibraryService.remove(repository, confirmed && confirmSkillRemovals(confirmed))
      setRemoval(null)
    } catch (failure) {
      const latest = requiredSkillRemovals(failure)
      setRemoval(latest && { repository, items: latest, changed: confirmed !== null })
      if (latest) return
      setError(new Error(skillErrorMessage(failure, 'ai.common.operationFailed')))
    } finally {
      setDeleting(null)
    }
    void client.invalidateQueries({ queryKey: queryKeys.skillRepositories.list })
    void client.invalidateQueries({ queryKey: queryKeys.agents.list })
  }

  const add = () => { setError(null); setEditor({}) }
  return <ResourcePageLayout
    title={t('settings.sections.skills')}
    total={items.length}
    matched={matched.length}
    search={search}
    onSearchChange={setSearch}
    busy={repositories.isPending}
    error={repositories.error}
    showStaleList={repositories.isRefetchError}
    mutationError={error}
    onRetry={() => void repositories.refetch()}
    create={{ label: t('skills.add'), onClick: add }}
    content={items.length === 0
      ? <ResourceEmptyState icon={Package} title={t('skills.empty')} description={t('skills.emptyHint')} action={t('skills.add')} onCreate={add} />
      : <ResourceGrid>
        {matched.map(repository => {
          const name = repositoryName(repository.repository)
          const meta: ResourceCardMetaRow[] = [
            [t('skills.branch'), repository.branch],
            [t('skills.commit'), <Mono title={repository.commitId}>{repository.commitId.slice(0, 7)}</Mono>],
          ]
          if (repository.accessToken.configured) meta.push([t('skills.token'), t('skills.tokenConfigured')])
          meta.push({ label: t('skills.skills'), tags: repository.skills.map(skill => skill.name) })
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
                loading={deleting === repository.id && !removal} disabled={deleting !== null}
                onClick={() => void remove(repository, null)}>
                <Trash2 aria-hidden="true" />{t('skills.delete')}
              </Button>
            </>} />
        })}
      </ResourceGrid>}
  >
    {editor && <SkillRepositoryDialog repository={editor.repository} autoPreview={editor.autoPreview}
      title={editor.repository
        ? t(editor.autoPreview ? 'skills.checkLabel' : 'skills.editLabel', { name: repositoryName(editor.repository.repository) })
        : t('skills.add')}
      onClose={() => setEditor(null)} />}
    {removal && <SkillRemovalDialog title={t('skills.deleteLabel', { name: repositoryName(removal.repository.repository) })}
      removals={removal.items} notice={removal.changed ? t('skills.removal.changed') : null}
      pending={deleting !== null} onConfirm={() => void remove(removal.repository, removal.items)} onClose={() => setRemoval(null)} />}
  </ResourcePageLayout>
}
