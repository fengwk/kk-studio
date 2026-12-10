import { useEffect, useId, useRef, useState, useSyncExternalStore } from 'react'
import { Link } from 'react-router'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { MoreHorizontal, Share2, Unlink } from 'lucide-react'
import { useApplicationEvents } from '@/shared/app-events/context'
import { useResourceSync } from '@/shared/app-events/useResourceSync'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { apiErrorCategoryKey } from '@/shared/lib/user-facing-error'
import { apiErrorDetail, isConflictReason } from '@/shared/api/client'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { Menu } from '@/shared/ui/overlays/Menu'
import { EnvironmentList } from '@/features/environment/ide/EnvironmentList'
import type { IdePaneLocation, PaneOpenTarget } from './pane-target'
import { chatSpaceKeys } from './queries'
import { SidebarSection } from './SidebarSection'
import { useSpaceWrite } from './useSpaceWrite'
import { listChatSpaceAgents, listChatSpaceEnvironments, shareChatSpaceEnvironment, unshareChatSpaceEnvironment } from './chat-space-api'

export function SpaceEnvironments({ spaceId, userId, open, paneLocation }: {
  spaceId: string
  userId: string
  paneLocation?: IdePaneLocation
  open?: (target: PaneOpenTarget, anchor: HTMLButtonElement) => void
}) {
  const { t } = useI18n()
  const client = useQueryClient()
  const { fileTransfers } = useApplicationEvents()
  const activeTransfers = useSyncExternalStore(fileTransfers.subscribe, fileTransfers.snapshot)
  const environmentsKey = [...chatSpaceKeys.space(spaceId), 'environments']
  const environments = useQuery({ queryKey: environmentsKey,
    queryFn: ({ signal }) => listChatSpaceEnvironments(spaceId, signal) })
  const agents = useQuery({ queryKey: chatSpaceKeys.agents(spaceId), queryFn: ({ signal }) => listChatSpaceAgents(spaceId, signal) })
  const sharePromptId = useId()
  const [target, setTarget] = useState<{ id: string; name: string }>()
  useResourceSync(open ? null : { kind: 'environments' }, {
    sync: () => client.invalidateQueries({ queryKey: environmentsKey }), syncOn: name => name === 'changed',
  })
  const [receipt, setReceipt] = useState<{ name: string; shared: boolean }>()
  const change = useSpaceWrite(spaceId)
  const close = () => { setTarget(undefined); change.reset() }
  const back = { from: `/spaces/${spaceId}` }
  return <div className="chat-space-sections">
    <SidebarSection title={t('chatSpace.availableEnvironments')} count={environments.data?.length}>
      {environments.isPending && <LoadingIndicator label={t('chatSpace.loading')} />}
      {environments.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
        action={<Button onClick={() => void environments.refetch()}>{t('shared.retry')}</Button>} />}
      {environments.isSuccess && (environments.data.length === 0 ? <>
        <p className="chat-space-section-note">{t('chatSpace.noEnvironments')}</p>
        <Link className="chat-space-section-link" to="/settings/environments" state={back}>{t('chatSpace.openEnvironmentSettings')}</Link>
      </> :
        <EnvironmentList paneLocation={paneLocation} transfers={activeTransfers.filter(transfer => transfer.spaceId === spaceId)} environments={environments.data} userId={userId} open={open}
          actions={environment => environment.ownerId === userId && <EnvironmentActions name={environment.name} shared={environment.sharedInSpace}
            disabled={change.pending || environments.isFetching}
            share={() => { setReceipt(undefined); change.reset(); setTarget(environment) }}
            unshare={() => {
              setReceipt(undefined)
              void change.run(() => unshareChatSpaceEnvironment(spaceId, environment.id),
                () => setReceipt({ name: environment.name, shared: false }))
            }} />} />)}
      {receipt && <p role="status" className="chat-space-section-note">{t(receipt.shared ? 'chatSpace.shareApplied' : 'chatSpace.unshareApplied', { name: receipt.name })}</p>}
      {Boolean(change.error) && !target && <FieldError role="alert">{errorMessage(change.error, t)}</FieldError>}
    </SidebarSection>
    <SidebarSection title={t('chatSpace.sharedAgents')} count={agents.data?.length}>
      {agents.isPending && <LoadingIndicator label={t('chatSpace.loading')} />}
      {agents.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
        action={<Button onClick={() => void agents.refetch()}>{t('shared.retry')}</Button>} />}
      {agents.isSuccess && (agents.data.length === 0
        ? <p className="chat-space-section-note">{t('chatSpace.noSharedAgents')}</p>
        : <ul className="chat-space-space-list">{agents.data.map(agent => <li className="chat-space-space-name" key={agent.id}>{agent.name}</li>)}</ul>)}
      <Link className="chat-space-section-link" to="/settings/agents" state={back}>{t('chatSpace.openAgentSettings')}</Link>
    </SidebarSection>
    {target && <Dialog role="alertdialog" title={t('chatSpace.shareAsset', { name: target.name })}
      ariaDescribedBy={sharePromptId} initialFocusSelector="[data-autofocus]" pending={change.pending} onClose={close}>
      <div className="modal-body">
        <p id={sharePromptId}>{t('chatSpace.shareEnvironmentPrompt')}</p>
        {Boolean(change.error) && <FieldError role="alert">{errorMessage(change.error, t)}</FieldError>}
      </div>
      <div className="modal-footer">
        <Button variant="secondary" data-autofocus disabled={change.pending} onClick={close}>{t('shared.cancel')}</Button>
        <Button loading={change.pending} onClick={() => void change.run(() => shareChatSpaceEnvironment(spaceId, target.id),
          () => { setReceipt({ name: target.name, shared: true }); setTarget(undefined) })}>{t('chatSpace.share')}</Button>
      </div>
    </Dialog>}
  </div>
}

function errorMessage(failure: unknown, t: (key: TranslationKey) => string) {
  if (isConflictReason(failure, 'ASSET_UNAVAILABLE')) {
    return t('chatSpace.unavailable')
  }
  const categoryKey = apiErrorCategoryKey(failure)
  return categoryKey ? t(categoryKey) : apiErrorDetail(failure) ?? t('shared.requestFailed')
}

function EnvironmentActions({ name, shared, disabled, share, unshare }: {
  name: string; shared: boolean; disabled: boolean; share: () => void; unshare: () => void
}) {
  const { t } = useI18n()
  const [anchor, setAnchor] = useState<HTMLButtonElement>()
  const host = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (!anchor) return
    const outside = (event: PointerEvent) => { if (event.target instanceof Node && !host.current?.contains(event.target)) setAnchor(undefined) }
    document.addEventListener('pointerdown', outside)
    return () => document.removeEventListener('pointerdown', outside)
  }, [anchor])
  // The directory includes owned environments whether or not they are shared.
  return <div className="chat-space-row-menu" ref={host}>
    <IconButton className="chat-space-touch" label={t('chatSpace.actions', { name })} size="compact"
      aria-haspopup="menu" aria-expanded={Boolean(anchor)} disabled={disabled}
      onClick={event => setAnchor(anchor ? undefined : event.currentTarget)}><MoreHorizontal /></IconButton>
    {anchor && <Menu returnFocusTo={anchor} onClose={() => setAnchor(undefined)} items={[
      shared
        ? { icon: <Unlink />, label: t('chatSpace.unshare'), disabled, onSelect: unshare }
        : { icon: <Share2 />, label: t('chatSpace.share'), disabled, onSelect: share },
    ]} />}
  </div>
}
