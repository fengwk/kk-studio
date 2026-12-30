import { useState } from 'react'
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
import { leaveChatSpace, listChatSpaceUserDirectory, putChatSpaceMember, removeChatSpaceMember, renameChatSpace, deleteChatSpace, transferChatSpace } from './chat-space-api'
import { SpaceNameDialog } from './SpaceNameDialog'
import { isVersionConflict } from './chat-space-action-retry'
import { useSpaceWrite } from './useSpaceWrite'
import { DeleteConfirmationDialog } from './DeleteConfirmationDialog'

export function SpaceMembersDialog({ space, empty, userId, refreshSpaces, onLeft, close }: {
  empty: boolean
  space: ChatSpaceDTO
  userId: string
  refreshSpaces: () => Promise<void>
  onLeft: () => void
  close: () => void
}) {
  const { t } = useI18n()
  const members = useQuery(chatSpaceMembersQuery(space.id))
  const self = members.isSuccess ? members.data.find(member => member.userId === userId) : undefined
  const owner = Boolean(self) && userId === space.ownerUserId
  const users = useQuery({ queryKey: [...chatSpaceKeys.space(space.id), 'users'], enabled: owner,
    queryFn: dropDataOnRejection(signal => listChatSpaceUserDirectory(space.id, signal)) })
  const [selection, setSelection] = useState('')
  const [renameId, setRenameId] = useState<symbol>()
  const [confirm, setConfirm] = useState<{ kind: 'leave' } | { kind: 'delete'; version: string }
    | { kind: 'transfer' | 'remove'; member: ChatSpaceMemberDTO }>()
  const transferable = (id: string) => users.isSuccess && users.data.some(user => user.id === id)
  if (!owner && renameId) setRenameId(undefined)
  if (confirm && (confirm.kind === 'leave' ? !self || owner : !owner
    || (confirm.kind === 'delete' && (!empty || confirm.version !== space.version))
    || ('member' in confirm && !members.data?.some(member => member.userId === confirm.member.userId))
    || (confirm.kind === 'transfer' && !transferable(confirm.member.userId)))) setConfirm(undefined)
  const change = useSpaceWrite(space.id)
  const candidates = users.data?.filter(user => !members.data?.some(member => member.userId === user.id)) ?? []
  const enabled = members.isSuccess && !members.isFetching && !change.pending
  const closeConfirm = () => { setConfirm(undefined); change.reset() }
  const error = change.error ? t(isConflictReason(change.error, 'SPACE_NOT_EMPTY') ? 'chatSpace.spaceNotEmpty'
    : isVersionConflict(change.error) ? 'chatSpace.versionConflict' : 'shared.requestFailed') : undefined
  const confirmLabel = t(confirm?.kind === 'transfer' ? 'chatSpace.transfer'
    : confirm?.kind === 'remove' ? 'chatSpace.removeMember' : 'chatSpace.leaveSpace')
  const confirmTitle = confirm && 'member' in confirm ? t(confirm.kind === 'transfer' ? 'chatSpace.transferTo' : 'chatSpace.removeMemberName',
    { name: confirm.member.username ?? confirm.member.userId }) : confirmLabel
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
              {member.userId === space.ownerUserId && <Badge tone="accent">{t('chatSpace.owner')}</Badge>}
              {owner && !ownRow && transferable(member.userId) && <Button variant="secondary" size="compact" disabled={!enabled || users.isFetching}
                aria-label={t('chatSpace.transferTo', { name })} onClick={() => {
                  change.reset(); setConfirm({ kind: 'transfer', member })
                }}>{t('chatSpace.transfer')}</Button>}
              {owner && !ownRow && <Button variant="secondary" size="compact" disabled={!enabled}
                aria-label={t('chatSpace.removeMemberName', { name })} onClick={() => {
                  change.reset(); setConfirm({ kind: 'remove', member })
                }}>{t('chatSpace.removeMember')}</Button>}
            </li>
          })}
        </ul>}
        {owner && users.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
          action={<Button onClick={() => void users.refetch()}>{t('shared.retry')}</Button>} />}
        {owner && users.isSuccess && candidates.length === 0 && <p className="chat-space-space-hint">
          {t('chatSpace.noOtherAccountsToAdd')}
        </p>}
        {owner && candidates.length > 0 && <div className="chat-space-space-actions">
          <Select className="chat-space-space-account-select" touch aria-label={t('chatSpace.chooseAccount')} placeholder={t('chatSpace.chooseAccount')} value={selection}
            disabled={!enabled || users.isFetching} onChange={setSelection}
            options={candidates.map(user => ({ label: user.username, value: user.id }))} />
          <Button disabled={!enabled || users.isFetching || !candidates.some(user => user.id === selection)}
            onClick={() => void change.run(() => putChatSpaceMember(space.id, selection), () => setSelection(''))}>
            {t('chatSpace.addMember')}
          </Button>
        </div>}
        {owner && !empty && <p className="chat-space-space-hint">{t('chatSpace.spaceNotEmpty')}</p>}
        {error && !confirm && <FieldError role="alert">{error}</FieldError>}
      </div>
      {self && <div className="modal-footer chat-space-space-actions">
        {owner && <>
          <Button variant="secondary" disabled={!enabled} onClick={() => setRenameId(Symbol())}>{t('chatSpace.renameSpace')}</Button>
          <Button variant="secondary" danger disabled={!enabled || !empty}
            onClick={() => { change.reset(); setConfirm({ kind: 'delete', version: space.version }) }}>{t('chatSpace.deleteSpace')}</Button>
        </>}
        {!owner && <Button variant="secondary" disabled={!enabled}
          onClick={() => { change.reset(); setConfirm({ kind: 'leave' }) }}>{t('chatSpace.leaveSpace')}</Button>}
      </div>}
    </Dialog>
    {owner && renameId && <SpaceNameDialog initialName={space.title}
      close={() => setRenameId(current => current === renameId ? undefined : current)} save={async title => {
      try {
        await renameChatSpace(space.id, { title, expectedVersion: space.version })
      } finally {
        await refreshSpaces()
      }
    }} />}
    {confirm?.kind === 'delete' && <DeleteConfirmationDialog title={t('chatSpace.deleteSpace')} expected={space.title}
      description={t('chatSpace.deletePrompt')} pending={change.pending} error={error} close={closeConfirm}
      confirm={name => void change.run(async () => {
        try {
          await deleteChatSpace(space.id, { name, expectedVersion: confirm.version })
          onLeft()
        } finally {
          await refreshSpaces()
        }
      })} />}
    <ConfirmActionModal pending={change.pending} confirmDisabled={!enabled || (confirm?.kind === 'transfer' && users.isFetching)}
      error={error} onClose={closeConfirm} modal={confirm && confirm.kind !== 'delete' ? {
      title: confirmTitle,
      description: t(confirm.kind === 'transfer' ? 'chatSpace.transferPrompt'
        : confirm.kind === 'remove' ? 'chatSpace.removeMemberPrompt' : 'chatSpace.leavePrompt'),
      confirmLabel,
      tone: 'danger', onConfirm: () => {
        if (!enabled) return
        if (confirm.kind === 'transfer') void change.run(async () => {
          try {
            await transferChatSpace(space.id, { userId: confirm.member.userId, expectedVersion: space.version })
          } finally {
            await refreshSpaces()
          }
        }, closeConfirm)
        else if (confirm.kind === 'remove') void change.run(() => removeChatSpaceMember(space.id, confirm.member.userId), closeConfirm)
        else void change.run(async () => { await leaveChatSpace(space.id); onLeft() })
      },
    } : null} />
  </>
}
