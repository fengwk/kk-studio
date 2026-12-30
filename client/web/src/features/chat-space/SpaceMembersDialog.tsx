import { useEffect, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { isConflictReason } from '@/shared/api/client'
import { dropDataOnRejection } from '@/shared/api/query-rejection'
import type { ChatSpaceDTO, ChatSpaceMemberDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { Select } from '@/shared/ui/controls/Select'
import { Badge } from '@/shared/ui/data/Badge'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { chatSpaceKeys, chatSpaceMembersQuery } from './queries'
import { leaveChatSpace, listChatSpaceUserDirectory, putChatSpaceMember, removeChatSpaceMember, renameChatSpace, setChatSpaceArchived } from './chat-space-api'
import { SpaceNameDialog } from './SpaceNameDialog'
import { isVersionConflict } from './chat-space-action-retry'
import { useSpaceWrite } from './useSpaceWrite'

export function SpaceMembersDialog({ space, userId, refreshSpaces, onLeft, close }: {
  space: ChatSpaceDTO
  userId: string
  refreshSpaces: () => Promise<void>
  onLeft: () => void
  close: () => void
}) {
  const { t } = useI18n()
  const members = useQuery(chatSpaceMembersQuery(space.id))
  const self = members.isSuccess ? members.data.find(member => member.userId === userId) : undefined
  const owner = self?.role === 'OWNER'
  const archived = space.archivedAt != null
  const lastOwner = owner && members.data?.filter(member => member.role === 'OWNER').length === 1
  const users = useQuery({ queryKey: [...chatSpaceKeys.space(space.id), 'users'], enabled: owner && !archived,
    queryFn: dropDataOnRejection(signal => listChatSpaceUserDirectory(space.id, signal)) })
  const [selection, setSelection] = useState('')
  const [renameId, setRenameId] = useState<symbol>()
  const [confirm, setConfirm] = useState<{ kind: 'archive' | 'leave' } | { kind: 'remove'; member: ChatSpaceMemberDTO }>()
  useEffect(() => {
    if (archived) {
      setRenameId(undefined)
      setConfirm(undefined)
    }
  }, [archived])
  const change = useSpaceWrite(space.id)
  const candidates = users.data?.filter(user => !members.data?.some(member => member.userId === user.id)) ?? []
  const enabled = members.isSuccess && !members.isFetching && !change.pending
  const closeConfirm = () => { setConfirm(undefined); change.reset() }
  const error = change.error ? t(isConflictReason(change.error, 'LAST_OWNER') ? 'chatSpace.lastOwner'
    : isVersionConflict(change.error) ? 'chatSpace.versionConflict' : 'shared.requestFailed') : undefined
  const roleLabel = (role: ChatSpaceMemberDTO['role']) => t(role === 'OWNER' ? 'chatSpace.owner' : 'chatSpace.member')
  const confirmLabel = t(confirm?.kind === 'archive' ? 'chatSpace.archiveSpace'
    : confirm?.kind === 'remove' ? 'chatSpace.removeMember' : 'chatSpace.leaveSpace')
  const confirmTitle = confirm?.kind === 'remove' ? t('chatSpace.removeMemberName', { name: confirm.member.username ?? confirm.member.userId })
    : confirmLabel
  const canConfirm = confirm?.kind === 'leave' ? Boolean(self) && !lastOwner : owner
  async function setArchived(archived: boolean) {
    try {
      await setChatSpaceArchived(space.id, { archived, expectedVersion: space.version })
    } finally {
      await refreshSpaces()
    }
  }
  return <>
    <Dialog title={t('chatSpace.members')} onClose={close} pending={change.pending} className="modal-touch-target">
      <div className="modal-body chat-space-space-fields">
        {members.isPending && <LoadingIndicator label={t('chatSpace.loading')} />}
        {members.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
          action={<Button onClick={() => void members.refetch()}>{t('shared.retry')}</Button>} />}
        {members.isSuccess && <ul className="chat-space-space-list">
          {members.data.map(member => {
            const name = member.username ?? member.userId
            const ownRow = member.userId === userId
            return <li key={member.userId} className="chat-space-space-row">
              <span className="chat-space-space-name">{name}</span>
              {owner && !(ownRow && lastOwner) ? <Select value={member.role} compact touch aria-label={t('chatSpace.roleFor', { name })}
                disabled={!enabled || archived} options={(['OWNER', 'MEMBER'] as const).map(role => ({ label: roleLabel(role), value: role }))}
                onChange={role => {
                  if (role !== member.role && (role === 'OWNER' || role === 'MEMBER')) {
                    void change.run(() => putChatSpaceMember(space.id, member.userId, { role }))
                  }
                }} /> : <Badge tone={member.role === 'OWNER' ? 'accent' : 'neutral'}>{roleLabel(member.role)}</Badge>}
              {owner && !ownRow && <Button variant="secondary" size="compact" disabled={!enabled || archived}
                aria-label={t('chatSpace.removeMemberName', { name })} onClick={() => {
                  change.reset(); setConfirm({ kind: 'remove', member })
                }}>{t('chatSpace.removeMember')}</Button>}
            </li>
          })}
        </ul>}
        {owner && users.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
          action={<Button onClick={() => void users.refetch()}>{t('shared.retry')}</Button>} />}
        {owner && !archived && users.isSuccess && candidates.length === 0 && <p className="chat-space-space-hint">
          {t('chatSpace.noOtherAccountsToAdd')}
        </p>}
        {owner && !archived && candidates.length > 0 && <div className="chat-space-space-actions">
          <Select className="chat-space-space-account-select" touch aria-label={t('chatSpace.chooseAccount')} placeholder={t('chatSpace.chooseAccount')} value={selection}
            disabled={!enabled || users.isFetching} onChange={setSelection}
            options={candidates.map(user => ({ label: user.username, value: user.id }))} />
          <Button disabled={!enabled || users.isFetching || !candidates.some(user => user.id === selection)}
            onClick={() => void change.run(() => putChatSpaceMember(space.id, selection, { role: 'MEMBER' }), () => setSelection(''))}>
            {t('chatSpace.addMember')}
          </Button>
        </div>}
        {lastOwner && <p className="chat-space-space-hint">{t('chatSpace.lastOwner')}</p>}
        {error && !confirm && <FieldError role="alert">{error}</FieldError>}
      </div>
      {self && <div className="modal-footer chat-space-space-actions">
        {owner && <>
          <Button variant="secondary" disabled={!enabled || archived} onClick={() => setRenameId(Symbol())}>{t('chatSpace.renameSpace')}</Button>
          {archived ? <Button variant="secondary" disabled={!enabled}
            onClick={() => void change.run(() => setArchived(false), undefined, chatSpaceKeys.members(space.id))}>{t('chatSpace.restoreSpace')}</Button>
            : !space.defaultForUserId && <Button variant="secondary" disabled={!enabled}
              onClick={() => { change.reset(); setConfirm({ kind: 'archive' }) }}>{t('chatSpace.archiveSpace')}</Button>}
        </>}
        <Button variant="secondary" disabled={!enabled || lastOwner || archived}
          onClick={() => { change.reset(); setConfirm({ kind: 'leave' }) }}>{t('chatSpace.leaveSpace')}</Button>
      </div>}
    </Dialog>
    {owner && !archived && renameId && <SpaceNameDialog initialName={space.title}
      close={() => setRenameId(current => current === renameId ? undefined : current)} save={async title => {
      try {
        await renameChatSpace(space.id, { title, expectedVersion: space.version })
      } finally {
        await refreshSpaces()
      }
    }} />}
    <ConfirmActionModal pending={change.pending} confirmDisabled={!enabled} error={error} onClose={closeConfirm} modal={confirm && !archived && canConfirm ? {
      title: confirmTitle,
      description: t(confirm.kind === 'archive' ? 'chatSpace.archivePrompt'
        : confirm.kind === 'remove' ? 'chatSpace.removeMemberPrompt' : 'chatSpace.leavePrompt'),
      confirmLabel,
      icon: confirm.kind === 'archive' ? 'archive' : undefined,
      tone: 'danger', onConfirm: () => {
        if (!enabled || archived) return
        if (confirm.kind === 'archive') void change.run(() => setArchived(true), closeConfirm, chatSpaceKeys.members(space.id))
        else if (confirm.kind === 'remove') void change.run(() => removeChatSpaceMember(space.id, confirm.member.userId), closeConfirm)
        else void change.run(async () => { await leaveChatSpace(space.id); onLeft() })
      },
    } : null} />
  </>
}
