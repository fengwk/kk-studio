import { useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Pencil, Server, Trash2 } from 'lucide-react'
import type { McpServerDTO } from '@/shared/api/generated/contracts'
import { ApiError } from '@/shared/api/client'
import { useI18n } from '@/shared/i18n'
import { includesSearch } from '@/shared/lib/search-utils'
import { ResourceCard } from '@/shared/ui/cards/ResourceCard'
import { ResourceEmptyState } from '@/shared/ui/cards/ResourceEmptyState'
import { ResourceGrid } from '@/shared/ui/cards/ResourceGrid'
import { ResourcePageLayout } from '@/shared/ui/cards/ResourcePageLayout'
import { Button } from '@/shared/ui/controls/Button'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { McpEditor } from './McpEditor'
import { mcpServersQuery } from '@/shared/api/catalog-queries'
import { mcpService } from '@/shared/api/mcp-service'

export function McpPage() {
  const { t } = useI18n()
  const client = useQueryClient()
  const list = useQuery(mcpServersQuery)
  const [search, setSearch] = useState('')
  const [editor, setEditor] = useState<{ server?: McpServerDTO } | null>(null)
  const [removal, setRemoval] = useState<McpServerDTO | null>(null)
  const items = list.data ?? []
  const matched = items.filter(({ name, config }) => includesSearch(name, search) || includesSearch(config.description ?? '', search))
  const refresh = () => client.invalidateQueries({ queryKey: mcpServersQuery.queryKey })
  const deletion = useMutation({
    mutationFn: (server: McpServerDTO) => mcpService.remove(server.id, server.version),
    onSuccess: () => setRemoval(null),
    onSettled: refresh,
  })
  const add = () => setEditor({})
  return <ResourcePageLayout title={t('ai.environment.mcp.servers')} total={items.length} matched={matched.length}
    search={search} onSearchChange={setSearch} busy={list.isPending} mutationError={null} error={list.error} showStaleList={list.isRefetchError}
    onRetry={() => void list.refetch()} create={{ label: t('ai.environment.mcp.add'), onClick: add }}
    content={!items.length
      ? <ResourceEmptyState icon={Server} title={t('mcp.empty')} description={t('mcp.emptyHint')}
          action={t('ai.environment.mcp.add')} onCreate={add} />
      : <ResourceGrid>{matched.map(server => {
        const { name, config } = server
        return <ResourceCard key={server.id} icon={<Server />} title={name} subtitle={config.description ?? undefined}
          badge={!config.enabled && t('mcp.disabled')}
          meta={[[t('ai.environment.mcp.type'), t(config.type === 'http' ? 'ai.environment.mcp.http' : 'ai.environment.mcp.stdio')]]}
          actions={<>
            <Button variant="secondary" size="compact" aria-label={t('mcp.edit', { name })} onClick={() => setEditor({ server })}>
              <Pencil aria-hidden="true" />{t('ai.catalog.action.edit')}
            </Button>
            <Button variant="secondary" size="compact" danger aria-label={t('mcp.delete', { name })} onClick={() => setRemoval(server)}>
              <Trash2 aria-hidden="true" />{t('ai.catalog.action.delete')}
            </Button>
          </>} />
      })}</ResourceGrid>}>
    {editor && <McpEditor server={editor.server} onClose={() => setEditor(null)} refresh={refresh} />}
    <ConfirmActionModal className="modal-touch-target" pending={deletion.isPending} modal={removal && {
      title: t('mcp.delete', { name: removal.name }), description: t('mcp.deleteHint'), tone: 'danger',
      confirmLabel: t('ai.catalog.action.delete'), onConfirm: () => deletion.mutate(removal),
    }} error={deletion.error && t(deletion.error instanceof ApiError && deletion.error.status === 409
      ? 'mcp.deleteConflict' : 'ai.common.operationFailed')}
    onClose={() => { setRemoval(null); deletion.reset() }} />
  </ResourcePageLayout>
}
