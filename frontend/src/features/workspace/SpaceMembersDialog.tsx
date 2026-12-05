import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { isConflictReason } from '@/shared/api/client'
import type { ChatSpaceDTO, ChatSpaceMemberDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { Select } from '@/shared/ui/controls/Select'
import { Badge } from '@/shared/ui/data/Badge'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { workspaceKeys } from './queries'
import { leaveChatSpace, listChatSpaceMembers, listChatSpaceUserDirectory, putChatSpaceMember, removeChatSpaceMember, renameChatSpace, setChatSpaceArchived } from './workspace-api'
import { SpaceNameDialog } from './SpaceNameDialog'
import { isVersionConflict } from './workspace-action-retry'
import { useSpaceWrite } from './useSpaceWrite'

export function SpaceMembersDialog({ space, userId, refreshSpaces, onLeft, close }: {
  space: ChatSpaceDTO
  userId: string
  refreshSpaces: () => Promise<void>
  onLeft: () => void
  close: () => void
}) {
  const { t } = useI18n()
  const members = useQuery({ queryKey: [...workspaceKeys.space(space.id), 'members'],
    queryFn: ({ signal }) => listChatSpaceMembers(space.id, signal) })
  const self = members.isSuccess ? members.data.find(member => member.userId === userId) : undefined
  const owner = self?.role === 'OWNER'
  const lastOwner = owner && members.data?.filter(member => member.role === 'OWNER').length === 1
  const users = useQuery({ queryKey: [...workspaceKeys.space(space.id), 'users'], enabled: owner,
    queryFn: ({ signal }) => listChatSpaceUserDirectory(space.id, signal) })
  const [selection, setSelection] = useState('')
  const [renaming, setRenaming] = useState(false)
  const [confirm, setConfirm] = useState<{ kind: 'archive' | 'leave' } | { kind: 'remove'; member: ChatSpaceMemberDTO }>()
  const change = useSpaceWrite(space.id)
  const candidates = users.data?.filter(user => !members.data?.some(member => member.userId === user.id)) ?? []
  const enabled = members.isSuccess && !members.isFetching && !change.pending
  const closeConfirm = () => { setConfirm(undefined); change.reset() }
  const error = change.error ? t(isConflictReason(change.error, 'LAST_OWNER') ? 'workspace.lastOwner'
    : isVersionConflict(change.error) ? 'workspace.versionConflict' : 'shared.requestFailed') : undefined
  const roleLabel = (role: ChatSpaceMemberDTO['role']) => t(role === 'OWNER' ? 'workspace.owner' : 'workspace.member')
  const confirmTitle = confirm?.kind === 'remove' ? t('workspace.removeMemberName', { name: confirm.member.username ?? confirm.member.userId })
    : t(confirm?.kind === 'leave' ? 'workspace.leaveSpace' : 'workspace.archiveSpace')
  const canConfirm = confirm?.kind === 'leave' ? Boolean(self) && !lastOwner : owner
  async function setArchived(archived: boolean) {
    try {
      await setChatSpaceArchived(space.id, { archived, expectedVersion: space.version })
    } finally {
      await refreshSpaces()
    }
  }
  return <>
    <Dialog title={t('workspace.members')} onClose={close} pending={change.pending} className="modal-touch-target">
      <div className="modal-body workspace-space-fields">
        {members.isPending && <StateBlock title={t('workspace.loading')} />}
        {members.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
          action={<Button onClick={() => void members.refetch()}>{t('shared.retry')}</Button>} />}
        {members.isSuccess && <ul className="workspace-space-list">
          {members.data.map(member => {
            const name = member.username ?? member.userId
            const ownRow = member.userId === userId
            return <li key={member.userId} className="workspace-space-row">
              <span className="workspace-space-name">{name}</span>
              {owner && !(ownRow && lastOwner) ? <Select value={member.role} compact touch aria-label={t('workspace.roleFor', { name })}
                disabled={!enabled} options={(['OWNER', 'MEMBER'] as const).map(role => ({ label: roleLabel(role), value: role }))}
                onChange={role => {
                  if (role !== member.role && (role === 'OWNER' || role === 'MEMBER')) {
                    void change.run(() => putChatSpaceMember(space.id, member.userId, { role }))
                  }
                }} /> : <Badge tone={member.role === 'OWNER' ? 'accent' : 'neutral'}>{roleLabel(member.role)}</Badge>}
              {owner && !ownRow && <Button variant="secondary" size="compact" disabled={!enabled}
                aria-label={t('workspace.removeMemberName', { name })} onClick={() => {
                  change.reset(); setConfirm({ kind: 'remove', member })
                }}>{t('workspace.removeMember')}</Button>}
            </li>
          })}
        </ul>}
        {owner && users.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
          action={<Button onClick={() => void users.refetch()}>{t('shared.retry')}</Button>} />}
        {owner && candidates.length > 0 && <div className="workspace-space-actions">
          <Select className="workspace-space-account-select" touch aria-label={t('workspace.chooseAccount')} placeholder={t('workspace.chooseAccount')} value={selection}
            disabled={!enabled || users.isFetching} onChange={setSelection}
            options={candidates.map(user => ({ label: user.username, value: user.id }))} />
          <Button disabled={!enabled || users.isFetching || !candidates.some(user => user.id === selection)}
            onClick={() => void change.run(() => putChatSpaceMember(space.id, selection, { role: 'MEMBER' }), () => setSelection(''))}>
            {t('workspace.addMember')}
          </Button>
        </div>}
        {lastOwner && <p className="workspace-space-hint">{t('workspace.lastOwner')}</p>}
        {error && !confirm && <FieldError role="alert">{error}</FieldError>}
      </div>
      {self && <div className="modal-footer workspace-space-actions">
        {owner && <>
          <Button variant="secondary" disabled={!enabled} onClick={() => setRenaming(true)}>{t('workspace.renameSpace')}</Button>
          {space.archivedAt != null ? <Button variant="secondary" disabled={!enabled}
            onClick={() => void change.run(() => setArchived(false))}>{t('workspace.restoreSpace')}</Button>
            : !space.defaultForUserId && <Button variant="secondary" disabled={!enabled}
              onClick={() => { change.reset(); setConfirm({ kind: 'archive' }) }}>{t('workspace.archiveSpace')}</Button>}
        </>}
        <Button variant="secondary" disabled={!enabled || lastOwner}
          onClick={() => { change.reset(); setConfirm({ kind: 'leave' }) }}>{t('workspace.leaveSpace')}</Button>
      </div>}
    </Dialog>
    {owner && renaming && <SpaceNameDialog initialName={space.title} close={() => setRenaming(false)} save={async title => {
      try {
        await renameChatSpace(space.id, { title, expectedVersion: space.version })
      } finally {
        await refreshSpaces()
      }
    }} />}
    <ConfirmActionModal pending={change.pending} error={error} onClose={closeConfirm} modal={confirm && canConfirm ? {
      title: confirmTitle,
      description: t(confirm.kind === 'remove' ? 'workspace.removeMemberPrompt' : confirm.kind === 'leave' ? 'workspace.leavePrompt' : 'workspace.archivePrompt'),
      confirmLabel: t(confirm.kind === 'remove' ? 'workspace.removeMember' : confirm.kind === 'leave' ? 'workspace.leaveSpace' : 'workspace.archiveSpace'),
      tone: 'danger', onConfirm: () => {
        if (!enabled) return
        if (confirm.kind === 'remove') void change.run(() => removeChatSpaceMember(space.id, confirm.member.userId), closeConfirm)
        else if (confirm.kind === 'leave') void change.run(async () => { await leaveChatSpace(space.id); onLeft() })
        else void change.run(() => setArchived(true), closeConfirm)
      },
    } : null} />
  </>
}
