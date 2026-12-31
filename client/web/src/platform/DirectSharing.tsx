import { useContext, useId, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Info } from 'lucide-react'
import { request } from '@/shared/api/client'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { assetPrefix, workbenchAssets, WorkbenchClients, type AssetKind } from './workbench-assets'

type Asset = { kind: AssetKind; id: string; name: string }

export function SharingDialog({ kind, id, name, onClose }: Asset & { onClose: () => void }) {
  const { t } = useI18n()
  const [userId, setUserId] = useState('')
  const [confirm, setConfirm] = useState(false)
  const description = useId()
  const recipients = useQuery({
    queryKey: ['shares', kind, id], gcTime: 0,
    queryFn: ({ signal }) => kind === 'agents'
      ? request('GET /api/platform/agents/{id}/shares', { path: { id } }, { signal })
      : request('GET /api/platform/environments/{id}/shares', { path: { id } }, { signal }),
  })
  const change = useMutation({
    mutationFn: ({ grant, userId }: { grant: boolean; userId: string }) => {
      const path = { id, userId }
      if (kind === 'agents') return grant
        ? request('PUT /api/platform/agents/{id}/shares/{userId}', { path })
        : request('DELETE /api/platform/agents/{id}/shares/{userId}', { path })
      return grant
        ? request('PUT /api/platform/environments/{id}/shares/{userId}', { path })
        : request('DELETE /api/platform/environments/{id}/shares/{userId}', { path })
    },
    onSuccess: async () => {
      setConfirm(false)
      setUserId('')
      await recipients.refetch()
    },
  })
  const valid = /^[1-9]\d{0,18}$/.test(userId) && BigInt(userId) <= 9223372036854775807n
    && !recipients.data?.some(user => user.userId === userId)
  const cancel = () => { change.reset(); setConfirm(false) }
  if (confirm) return <Dialog key="confirm" role="alertdialog" title={t('space.shareAsset', { name })}
    pending={change.isPending} onClose={cancel} initialFocusSelector="[data-cancel]" ariaDescribedBy={description}>
    <div className="modal-body" id={description}>
      <p>{t('space.recipient')}: {userId}</p>
      <p>{t(kind === 'environments' ? 'space.shareEnvironmentPrompt' : 'space.shareAgentPrompt')}</p>
      {change.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
    </div>
    <div className="modal-footer">
      <Button variant="secondary" data-cancel disabled={change.isPending} onClick={cancel}>{t('shared.cancel')}</Button>
      <Button danger loading={change.isPending} onClick={() => change.mutate({ grant: true, userId })}>{t('shared.confirm')}</Button>
    </div>
  </Dialog>
  return <Dialog title={t('space.assetSharingTitle', { name })} pending={change.isPending} onClose={onClose}>
    <div className="modal-body">
      {recipients.isPending && <LoadingIndicator label={t('space.loading')} />}
      {recipients.isError && <Button onClick={() => void recipients.refetch()}>{t('shared.retry')}</Button>}
      {recipients.isSuccess && <>
        <label>{t('space.recipient')}<TextInput inputMode="numeric" value={userId} disabled={change.isPending}
          onChange={event => setUserId(event.target.value.trim())} /></label>
        {recipients.data.map(user => <div className="ui-list-row" key={user.userId}>
          <span className="ui-list-row-label">{user.username} · {user.userId} {user.disabled && t('space.disabledUser')}</span>
          <Button size="compact" variant="secondary" danger disabled={change.isPending}
            aria-label={`${t('space.unshare')} ${user.username}`}
            onClick={() => change.mutate({ grant: false, userId: user.userId })}>{t('space.unshare')}</Button>
        </div>)}
      </>}
      {change.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
    </div>
    <div className="modal-footer">
      <Button disabled={!valid || !recipients.isSuccess || change.isPending}
        onClick={() => { change.reset(); setConfirm(true) }}>{t('space.share')}</Button>
    </div>
  </Dialog>
}

type Borrowed = Asset & { ownerId: string; ceiling?: string[] }

export function BorrowedAsset(props: Borrowed) {
  const { t } = useI18n()
  const [open, setOpen] = useState(false)
  return <>
    <IconButton size="compact" label={t('space.borrowed', { name: props.name })} onClick={() => setOpen(true)}><Info /></IconButton>
    {open && <BorrowedDialog {...props} onClose={() => setOpen(false)} />}
  </>
}

function BorrowedDialog({ kind, id, name, ownerId, ceiling, onClose }: Borrowed & { onClose: () => void }) {
  const { t } = useI18n()
  const client = useQueryClient()
  const clients = useContext(WorkbenchClients)
  const [leave, setLeave] = useState(false)
  const [draft, setDraft] = useState<string[]>()
  const permissions = useQuery({
    queryKey: ['shares', 'cli', id], enabled: kind === 'agents', gcTime: 0,
    queryFn: ({ signal }) => request('GET /api/platform/agents/{id}/shares/me/cli-permissions', { path: { id } }, { signal }),
  })
  const selected = ceiling?.filter(value => (draft ?? permissions.data?.cliPermissions)?.includes(value)) ?? []
  const change = useMutation({
    mutationFn: () => {
      if (!leave) return request('PUT /api/platform/agents/{id}/shares/me/cli-permissions', { path: { id }, body: { cliPermissions: selected } })
      return kind === 'agents'
        ? request('DELETE /api/platform/agents/{id}/shares/me', { path: { id } })
        : request('DELETE /api/platform/environments/{id}/shares/me', { path: { id } })
    },
    onSuccess: async () => {
      if (leave) {
        const queryKey = kind === 'environments' ? workbenchAssets : assetPrefix(kind)
        await Promise.all((clients?.() ?? [client]).map(cache => cache.invalidateQueries({ queryKey })))
      } else await permissions.refetch()
      onClose()
    },
  })
  const cancel = () => { setLeave(false); change.reset() }
  return <Dialog key={String(leave)} role={leave ? 'alertdialog' : 'dialog'} title={t('space.borrowed', { name })}
    pending={change.isPending} onClose={leave ? cancel : onClose} initialFocusSelector={leave ? '[data-cancel]' : undefined}>
    <div className="modal-body">
      <p>{t('space.assetOwner', { id: ownerId })}</p>
      {leave ? <p>{t('space.leaveSharePrompt')}</p> : kind === 'agents' && <>
        <h3>{t('space.myCli')}</h3>
        {permissions.isPending && <LoadingIndicator label={t('space.loading')} />}
        {permissions.isError && <Button onClick={() => void permissions.refetch()}>{t('shared.retry')}</Button>}
        {permissions.isSuccess && (ceiling?.length ? ceiling.map(value => <div key={value}>
          <Checkbox disabled={change.isPending} checked={selected.includes(value)} label={value}
            onChange={checked => setDraft(checked ? [...selected, value] : selected.filter(item => item !== value))} />
        </div>) : <p>{t('space.noCli')}</p>)}
      </>}
      {change.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
    </div>
    <div className="modal-footer">
      {leave ? <>
        <Button variant="secondary" data-cancel disabled={change.isPending} onClick={cancel}>{t('shared.cancel')}</Button>
        <Button danger loading={change.isPending} onClick={() => change.mutate()}>{t('shared.confirm')}</Button>
      </> : <>
        <Button variant="secondary" danger disabled={change.isPending} onClick={() => { change.reset(); setLeave(true) }}>{t('space.leaveShare')}</Button>
        {kind === 'agents' && permissions.isSuccess && <Button disabled={!draft} loading={change.isPending}
          onClick={() => change.mutate()}>{t('space.saveCli')}</Button>}
      </>}
    </div>
  </Dialog>
}
