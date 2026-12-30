import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { isConflictReason } from '@/shared/api/client'
import { dropDataOnRejection } from '@/shared/api/query-rejection'
import type { SpaceDTO, SpaceMemberDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { Select } from '@/shared/ui/controls/Select'
import { Badge } from '@/shared/ui/data/Badge'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { spaceKeys, spaceMembersQuery } from './queries'
import { leaveSpace, listSpaceUserDirectory, putSpaceMember, removeSpaceMember, renameSpace, deleteSpace, transferSpace } from './space-api'
import { SpaceNameDialog } from './SpaceNameDialog'
import { isVersionConflict } from './space-action-retry'
import { useSpaceWrite } from './useSpaceWrite'
import { DeleteConfirmationDialog } from './DeleteConfirmationDialog'

export function SpaceMembersDialog({ space, empty, userId, refreshSpaces, onLeft, close }: {
  empty: boolean
  space: SpaceDTO
  userId: string
  refreshSpaces: () => Promise<void>
  onLeft: () => void
  close: () => void
}) {
  const { t } = useI18n()
  const members = useQuery(spaceMembersQuery(space.id))
  const self = members.isSuccess ? members.data.find(member => member.userId === userId) : undefined
  const owner = Boolean(self) && userId === space.ownerUserId
  const users = useQuery({ queryKey: [...spaceKeys.space(space.id), 'users'], enabled: owner,
    queryFn: dropDataOnRejection(signal => listSpaceUserDirectory(space.id, signal)) })
  const [selection, setSelection] = useState('')
  const [renameId, setRenameId] = useState<symbol>()
  const [confirm, setConfirm] = useState<{ kind: 'leave' } | { kind: 'delete'; version: string }
    | { kind: 'transfer' | 'remove'; member: SpaceMemberDTO }>()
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
  const error = change.error ? t(isConflictReason(change.error, 'SPACE_NOT_EMPTY') ? 'space.spaceNotEmpty'
    : isVersionConflict(change.error) ? 'space.versionConflict' : 'shared.requestFailed') : undefined
  const confirmLabel = t(confirm?.kind === 'transfer' ? 'space.transfer'
    : confirm?.kind === 'remove' ? 'space.removeMember' : 'space.leaveSpace')
  const confirmTitle = confirm && 'member' in confirm ? t(confirm.kind === 'transfer' ? 'space.transferTo' : 'space.removeMemberName',
    { name: confirm.member.username ?? confirm.member.userId }) : confirmLabel
  return <>
    <Dialog title={t('space.members')} onClose={close} pending={change.pending} className="modal-touch-target">
      <div className="modal-body space-space-fields">
        {members.isPending && <LoadingIndicator label={t('space.loading')} />}
        {members.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
          action={<Button onClick={() => void members.refetch()}>{t('shared.retry')}</Button>} />}
        {members.isSuccess && <ul className="space-space-list">
          {members.data.map(member => {
            const name = member.username ?? member.userId
            const ownRow = member.userId === userId
            return <li key={member.userId} className="space-space-row">
              <span className="space-space-name">{name}</span>
              {member.userId === space.ownerUserId && <Badge tone="accent">{t('space.owner')}</Badge>}
              {owner && !ownRow && transferable(member.userId) && <Button variant="secondary" size="compact" disabled={!enabled || users.isFetching}
                aria-label={t('space.transferTo', { name })} onClick={() => {
                  change.reset(); setConfirm({ kind: 'transfer', member })
                }}>{t('space.transfer')}</Button>}
              {owner && !ownRow && <Button variant="secondary" size="compact" disabled={!enabled}
                aria-label={t('space.removeMemberName', { name })} onClick={() => {
                  change.reset(); setConfirm({ kind: 'remove', member })
                }}>{t('space.removeMember')}</Button>}
            </li>
          })}
        </ul>}
        {owner && users.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
          action={<Button onClick={() => void users.refetch()}>{t('shared.retry')}</Button>} />}
        {owner && users.isSuccess && candidates.length === 0 && <p className="space-space-hint">
          {t('space.noOtherAccountsToAdd')}
        </p>}
        {owner && candidates.length > 0 && <div className="space-space-actions">
          <Select className="space-space-account-select" touch aria-label={t('space.chooseAccount')} placeholder={t('space.chooseAccount')} value={selection}
            disabled={!enabled || users.isFetching} onChange={setSelection}
            options={candidates.map(user => ({ label: user.username, value: user.id }))} />
          <Button disabled={!enabled || users.isFetching || !candidates.some(user => user.id === selection)}
            onClick={() => void change.run(() => putSpaceMember(space.id, selection), () => setSelection(''))}>
            {t('space.addMember')}
          </Button>
        </div>}
        {owner && !empty && <p className="space-space-hint">{t('space.spaceNotEmpty')}</p>}
        {error && !confirm && <FieldError role="alert">{error}</FieldError>}
      </div>
      {self && <div className="modal-footer space-space-actions">
        {owner && <>
          <Button variant="secondary" disabled={!enabled} onClick={() => setRenameId(Symbol())}>{t('space.renameSpace')}</Button>
          <Button variant="secondary" danger disabled={!enabled || !empty}
            onClick={() => { change.reset(); setConfirm({ kind: 'delete', version: space.version }) }}>{t('space.deleteSpace')}</Button>
        </>}
        {!owner && <Button variant="secondary" disabled={!enabled}
          onClick={() => { change.reset(); setConfirm({ kind: 'leave' }) }}>{t('space.leaveSpace')}</Button>}
      </div>}
    </Dialog>
    {owner && renameId && <SpaceNameDialog initialName={space.title}
      close={() => setRenameId(current => current === renameId ? undefined : current)} save={async title => {
      try {
        await renameSpace(space.id, { title, expectedVersion: space.version })
      } finally {
        await refreshSpaces()
      }
    }} />}
    {confirm?.kind === 'delete' && <DeleteConfirmationDialog title={t('space.deleteSpace')} expected={space.title}
      description={t('space.deletePrompt')} pending={change.pending} error={error} close={closeConfirm}
      confirm={name => void change.run(async () => {
        try {
          await deleteSpace(space.id, { name, expectedVersion: confirm.version })
          onLeft()
        } finally {
          await refreshSpaces()
        }
      })} />}
    <ConfirmActionModal pending={change.pending} confirmDisabled={!enabled || (confirm?.kind === 'transfer' && users.isFetching)}
      error={error} onClose={closeConfirm} modal={confirm && confirm.kind !== 'delete' ? {
      title: confirmTitle,
      description: t(confirm.kind === 'transfer' ? 'space.transferPrompt'
        : confirm.kind === 'remove' ? 'space.removeMemberPrompt' : 'space.leavePrompt'),
      confirmLabel,
      tone: 'danger', onConfirm: () => {
        if (!enabled) return
        if (confirm.kind === 'transfer') void change.run(async () => {
          try {
            await transferSpace(space.id, { userId: confirm.member.userId, expectedVersion: space.version })
          } finally {
            await refreshSpaces()
          }
        }, closeConfirm)
        else if (confirm.kind === 'remove') void change.run(() => removeSpaceMember(space.id, confirm.member.userId), closeConfirm)
        else void change.run(async () => { await leaveSpace(space.id); onLeft() })
      },
    } : null} />
  </>
}
