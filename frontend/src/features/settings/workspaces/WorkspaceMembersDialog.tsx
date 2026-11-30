import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { ApiError, request } from '@/shared/api/client'
import type { WorkspaceDTO, WorkspaceMemberDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { Select } from '@/shared/ui/controls/Select'
import { Badge } from '@/shared/ui/data/Badge'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { adminWorkspaceKeys, workspaceAdminApi } from './workspace-admin-api'

export function WorkspaceMembersDialog({ adminId, workspace, onClose }: {
  adminId: string
  workspace: WorkspaceDTO
  onClose: () => void
}) {
  const { t } = useI18n()
  const queryClient = useQueryClient()
  const queryKey = adminWorkspaceKeys.members(adminId, workspace.id)
  const members = useQuery({ queryKey, queryFn: ({ signal }) => workspaceAdminApi.members(workspace.id, signal), refetchOnWindowFocus: true })
  const users = useQuery({ queryKey: ['studio-users'], queryFn: ({ signal }) => request('GET /api/users', {}, { signal }), refetchOnWindowFocus: true })
  const [selection, setSelection] = useState('')
  const [removal, setRemoval] = useState<WorkspaceMemberDTO | null>(null)
  const [error, setError] = useState('')
  const [pending, setPending] = useState(false)
  const assigned = new Set(members.data?.map(member => member.userId))
  const candidates = (users.data ?? []).filter(user => user.enabled && !assigned.has(user.id))
  const selected = candidates.find(user => user.id === selection)
  const canChange = members.isSuccess && !members.isFetching && !pending
  const canAdd = canChange && users.isSuccess && !users.isFetching

  async function change(userId: string, add: boolean) {
    if (!canChange || (add && !canAdd)) return
    setPending(true)
    setError('')
    let failure: string | undefined
    try {
      await workspaceAdminApi.setMember(workspace.id, userId, add)
      if (add) setSelection('')
    } catch (cause) {
      if (cause instanceof ApiError && cause.reason === 'USER_DISABLED') {
        failure = t('settings.workspaces.memberDisabled')
      } else if (cause instanceof ApiError && (cause.status === undefined || cause.status >= 500)) {
        failure = t('settings.workspaces.memberChangeUnknown')
      } else {
        failure = t('shared.requestFailed')
      }
      if (add) void queryClient.invalidateQueries({ queryKey: ['studio-users'], exact: true })
    } finally {
      // Even without a receipt the server may have applied the change; reread before further writes.
      await queryClient.invalidateQueries({ queryKey, exact: true })
      setRemoval(null)
      setError(failure ?? '')
      setPending(false)
    }
  }

  const memberLabel = (member: WorkspaceMemberDTO) => t('settings.workspaces.removeMemberLabel', { name: member.username })
  return <>
    <Dialog title={t('settings.workspaces.membersTitle', { name: workspace.title })} pending={pending} onClose={onClose} className="modal-touch-target">
      <div className="modal-body workspace-settings-fields">
        {members.isPending && <StateBlock title={t('settings.loading')} />}
        {members.isError && <StateBlock tone="danger" title={t('settings.workspaces.membersLoadError')}
          action={<Button onClick={() => void members.refetch()}>{t('settings.retry')}</Button>} />}
        {members.isSuccess && (members.data.length === 0 ? <StateBlock title={t('settings.workspaces.noMembers')} /> :
          <ul className="workspace-settings-members">
            {members.data.map(member => <li className="workspace-settings-member" key={member.userId}>
              <span className="workspace-settings-member-name">{member.username}</span>
              {!member.enabled && <Badge>{t('users.disabled')}</Badge>}
              <Button variant="secondary" size="compact" aria-label={memberLabel(member)} disabled={!canChange}
                onClick={() => setRemoval(member)}>{t('settings.workspaces.removeMember')}</Button>
            </li>)}
          </ul>)}
        {users.isError && <StateBlock tone="danger" title={t('settings.workspaces.usersLoadError')}
          action={<Button disabled={pending} onClick={() => void users.refetch()}>{t('settings.retry')}</Button>} />}
        {members.isSuccess && users.isSuccess && (candidates.length === 0
          ? <StateBlock title={t('settings.workspaces.noEligibleUsers')} />
          : <div className="workspace-settings-add">
            <Select className="workspace-settings-user-select" aria-label={t('settings.workspaces.selectUser')} placeholder={t('settings.workspaces.selectUser')}
              value={selected?.id ?? ''} disabled={!canAdd} onChange={setSelection}
              options={candidates.map(user => ({ label: user.username, value: user.id }))} />
            <Button disabled={!selected || !canAdd} loading={pending && !removal} onClick={() => selected && void change(selected.id, true)}>
              {t('settings.workspaces.addMember')}
            </Button>
          </div>)}
        {error && <FieldError role="alert">{error}</FieldError>}
      </div>
    </Dialog>
    <ConfirmActionModal pending={pending} onClose={() => setRemoval(null)} modal={removal ? {
      title: memberLabel(removal), description: t('settings.workspaces.removeMemberPrompt'), tone: 'danger',
      confirmLabel: t('settings.workspaces.removeMember'), onConfirm: () => void change(removal.userId, false),
    } : null} />
  </>
}
