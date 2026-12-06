import { useEffect, useRef, useState } from 'react'
import { Link } from 'react-router'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { MoreHorizontal } from 'lucide-react'
import type { ChatSpaceAssetDTO } from '@/shared/api/generated/contracts'
import { useResourceSync } from '@/shared/app-events/useResourceSync'
import { agentService } from '@/shared/api/agent-service'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { apiErrorCategoryKey } from '@/shared/lib/user-facing-error'
import { apiErrorDetail, isConflictReason } from '@/shared/api/client'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { Badge } from '@/shared/ui/data/Badge'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { Menu } from '@/shared/ui/overlays/Menu'
import { chatSpaceKeys } from './queries'
import { useSpaceWrite } from './useSpaceWrite'
import { listChatSpaceAgents, listChatSpaceEnvironments, shareChatSpaceEnvironment, unshareChatSpaceAgent, unshareChatSpaceEnvironment } from './chat-space-api'

export function SpaceEnvironments({ spaceId, userId }: { spaceId: string; userId: string }) {
  const { t } = useI18n()
  const client = useQueryClient()
  const environmentsKey = [...chatSpaceKeys.space(spaceId), 'environments']
  const agentsKey = [...chatSpaceKeys.space(spaceId), 'agents']
  const environments = useQuery({ queryKey: environmentsKey,
    queryFn: ({ signal }) => listChatSpaceEnvironments(spaceId, signal) })
  const agents = useQuery({ queryKey: agentsKey, queryFn: ({ signal }) => listChatSpaceAgents(spaceId, signal) })
  const hasSharedAgents = Boolean(agents.data?.length)
  const personalAgents = useQuery({ queryKey: ['catalog-agents', userId],
    queryFn: () => agentService.listAgents(), enabled: hasSharedAgents })
  const personalAgentIds = new Set(personalAgents.data?.map(agent => agent.id) ?? [])
  useResourceSync({ kind: 'environments' }, {
    sync: () => client.invalidateQueries({ queryKey: environmentsKey }), syncOn: name => name === 'changed',
  })
  const [confirmation, setConfirmation] = useState<ChatSpaceAssetDTO>()
  const [receipt, setReceipt] = useState<{ name: string; shared: boolean }>()
  const change = useSpaceWrite(spaceId)
  return <div className="chat-space-tree chat-space-space-fields">
    {environments.isPending && <StateBlock title={t('chatSpace.loading')} />}
    {environments.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
      action={<Button onClick={() => void environments.refetch()}>{t('shared.retry')}</Button>} />}
    {environments.isSuccess && (environments.data.length === 0 ? <StateBlock title={t('chatSpace.noEnvironments')}
      action={<Link className="btn-secondary is-compact" to="/settings/environments">{t('chatSpace.openEnvironmentSettings')}</Link>} /> :
      <ul className="chat-space-space-list">
        {environments.data.map(environment => {
          const owned = environment.ownerId === userId
          return <li key={environment.id} className="chat-space-space-row">
            <div className="chat-space-space-asset">
              <span className="chat-space-space-name">{environment.name}</span>
              <div className="chat-space-space-actions">
                <Badge>{t(owned ? 'chatSpace.owned' : 'chatSpace.shared')}</Badge>
                {owned && <Badge>{t(environment.sharedInSpace ? 'chatSpace.shared' : 'chatSpace.none')}</Badge>}
                <Badge tone={environment.online ? 'success' : 'neutral'}>{t(environment.online ? 'chatSpace.online' : 'chatSpace.offline')}</Badge>
              </div>
            </div>
            {owned && <EnvironmentActions name={environment.name} shared={environment.sharedInSpace}
              disabled={change.pending || environments.isFetching}
              share={() => { change.reset(); setReceipt(undefined); setConfirmation(environment) }}
              unshare={() => {
                setReceipt(undefined)
                void change.run(() => unshareChatSpaceEnvironment(spaceId, environment.id),
                  () => setReceipt({ name: environment.name, shared: false }))
              }} />}
          </li>
        })}
      </ul>)}
    <section>
      <h3>{t('chatSpace.sharedAgents')}</h3>
      {agents.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
        action={<Button onClick={() => void agents.refetch()}>{t('shared.retry')}</Button>} />}
      {hasSharedAgents && personalAgents.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
        action={<Button onClick={() => void personalAgents.refetch()}>{t('shared.retry')}</Button>} />}
      {agents.isSuccess && agents.data.length === 0 && <p className="chat-space-space-hint">
        {t('chatSpace.noSharedAgents')}
      </p>}
      {agents.isSuccess && agents.data.length > 0 && <ul className="chat-space-space-list">
        {agents.data.map(agent => <li key={agent.id} className="chat-space-space-row">
          <span className="chat-space-space-name">{agent.name}</span>
          {personalAgentIds.has(agent.id) && <Button variant="secondary" size="compact" disabled={change.pending || agents.isFetching || personalAgents.isFetching}
            onClick={() => void change.run(() => unshareChatSpaceAgent(spaceId, agent.id))}>{t('chatSpace.unshare')}</Button>}
        </li>)}
      </ul>}
    </section>
    {receipt && <p role="status" className="chat-space-space-hint">{t(receipt.shared ? 'chatSpace.shareApplied' : 'chatSpace.unshareApplied', { name: receipt.name })}</p>}
    {Boolean(change.error) && !confirmation && <FieldError role="alert">{errorMessage(change.error, t)}</FieldError>}
    {confirmation && <Dialog role="alertdialog" title={t('chatSpace.shareEnvironment', { name: confirmation.name })}
      pending={change.pending} onClose={() => { setConfirmation(undefined); change.reset() }}>
      <div className="modal-body chat-space-space-fields">
        <p className="chat-space-space-hint">{t('chatSpace.shareEnvironmentPrompt')}</p>
        {Boolean(change.error) && <FieldError role="alert">{errorMessage(change.error, t)}</FieldError>}
      </div>
      <div className="modal-footer">
        <Button variant="secondary" data-autofocus disabled={change.pending}
          onClick={() => { setConfirmation(undefined); change.reset() }}>{t('shared.cancel')}</Button>
        <Button loading={change.pending} onClick={() => void change.run(() => shareChatSpaceEnvironment(spaceId, confirmation.id),
          () => { setReceipt({ name: confirmation.name, shared: true }); setConfirmation(undefined) })}>{t('chatSpace.share')}</Button>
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
        ? { label: t('chatSpace.unshare'), disabled, onSelect: unshare }
        : { label: t('chatSpace.share'), disabled, onSelect: share },
    ]} />}
  </div>
}
