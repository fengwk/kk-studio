import { useQuery, useQueryClient } from '@tanstack/react-query'
import { PanelsTopLeft } from 'lucide-react'
import { useState } from 'react'
import type { WorkspaceDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { ResourceCard } from '@/shared/ui/cards/ResourceCard'
import { ResourceGrid } from '@/shared/ui/cards/ResourceGrid'
import { Button } from '@/shared/ui/controls/Button'
import { Badge } from '@/shared/ui/data/Badge'
import { CreateCard } from '@/shared/ui/feedback/CreateCard'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { adminWorkspaceKeys, workspaceAdminApi } from './workspace-admin-api'
import { CreateWorkspaceDialog, EditWorkspaceDialog } from './WorkspaceMetadataDialogs'
import { WorkspaceMembersDialog } from './WorkspaceMembersDialog'
import './workspaces.css'

type WorkspaceDialog = { kind: 'create' } | { kind: 'edit' | 'members'; workspace: WorkspaceDTO }

export function WorkspacesPage({ adminId }: { adminId: string }) {
  const { t } = useI18n()
  const queryClient = useQueryClient()
  const queryKey = adminWorkspaceKeys.list(adminId)
  const workspaces = useQuery({
    queryKey,
    queryFn: ({ signal }) => workspaceAdminApi.list(signal),
    refetchOnWindowFocus: true,
  })
  const [dialog, setDialog] = useState<WorkspaceDialog | null>(null)
  const close = () => setDialog(null)
  async function refresh() {
    // A first read may still be in flight when creation finishes.
    await queryClient.cancelQueries({ queryKey, exact: true })
    await queryClient.invalidateQueries({ queryKey, exact: true })
  }

  return <>
    {workspaces.isPending && <StateBlock title={t('settings.loading')} />}
    {workspaces.isError && <StateBlock tone="danger" title={t('settings.workspaces.loadError')}
      action={<Button onClick={() => void workspaces.refetch()}>{t('settings.retry')}</Button>} />}
    {workspaces.isSuccess && workspaces.data.length === 0 && <StateBlock title={t('settings.workspaces.empty')} />}
    <ResourceGrid columns="two">
      <CreateCard compact title={t('settings.workspaces.create')} onClick={() => setDialog({ kind: 'create' })} />
      {workspaces.data?.map(workspace => <ResourceCard key={workspace.id} icon={<PanelsTopLeft />} title={workspace.title}
        badge={workspace.archivedAt != null ? <Badge>{t('settings.workspaces.archived')}</Badge> : undefined}
        actions={<>
          <Button variant="secondary" size="compact" aria-label={t('settings.workspaces.editTitle', { name: workspace.title })} disabled={workspaces.isError}
            onClick={() => setDialog({ kind: 'edit', workspace })}>{t('settings.workspaces.edit')}</Button>
          <Button size="compact" aria-label={t('settings.workspaces.membersTitle', { name: workspace.title })} disabled={workspaces.isError}
            onClick={() => setDialog({ kind: 'members', workspace })}>{t('settings.workspaces.members')}</Button>
        </>} />)}
    </ResourceGrid>
    {dialog?.kind === 'create' && <CreateWorkspaceDialog refresh={refresh} onClose={close} />}
    {dialog?.kind === 'edit' && <EditWorkspaceDialog workspace={dialog.workspace} refresh={refresh} onClose={close} />}
    {dialog?.kind === 'members' && <WorkspaceMembersDialog adminId={adminId} workspace={dialog.workspace} onClose={close} />}
  </>
}
