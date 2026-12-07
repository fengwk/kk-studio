import { useEffect, useId, useRef, useState } from 'react'
import { Link } from 'react-router'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { MoreHorizontal } from 'lucide-react'
import type { AgentDTO } from '@/shared/api/generated/contracts'
import { useResourceSync } from '@/shared/app-events/useResourceSync'
import { agentService } from '@/shared/api/agent-service'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { apiErrorCategoryKey } from '@/shared/lib/user-facing-error'
import { apiErrorDetail, isConflictReason } from '@/shared/api/client'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { Badge } from '@/shared/ui/data/Badge'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { Menu } from '@/shared/ui/overlays/Menu'
import { IdeOpenButton } from '@/features/environment/ide/IdeOpenButton'
import { ENVIRONMENT_STATUS_LABEL_KEY, environmentDisplayStatus } from '@/features/environment/environment-utils'
import type { PaneOpenTarget } from './pane-target'
import { chatSpaceKeys } from './queries'
import { useSpaceWrite } from './useSpaceWrite'
import { listChatSpaceAgents, listChatSpaceEnvironments, shareChatSpaceAgent, shareChatSpaceEnvironment, unshareChatSpaceAgent, unshareChatSpaceEnvironment } from './chat-space-api'

type ShareStep = { kind: 'chooseAgent' }
  | { kind: 'agent'; asset: Pick<AgentDTO, 'id' | 'name' | 'driver'> }
  | { kind: 'environment'; asset: { id: string; name: string } }

export function SpaceEnvironments({ spaceId, userId, open }: {
  spaceId: string
  userId: string
  open?: (target: PaneOpenTarget, anchor: HTMLButtonElement) => void
}) {
  const { t } = useI18n()
  const client = useQueryClient()
  const environmentsKey = [...chatSpaceKeys.space(spaceId), 'environments']
  const environments = useQuery({ queryKey: environmentsKey,
    queryFn: ({ signal }) => listChatSpaceEnvironments(spaceId, signal) })
  const agents = useQuery({ queryKey: chatSpaceKeys.agents(spaceId), queryFn: ({ signal }) => listChatSpaceAgents(spaceId, signal) })
  const sharePromptId = useId()
  const [shareStep, setShareStep] = useState<ShareStep>()
  const choosingAgent = shareStep?.kind === 'chooseAgent'
  const confirmation = choosingAgent ? undefined : shareStep
  const personalAgentsKey = ['catalog-agents', userId]
  const hasSharedAgents = Boolean(agents.data?.length)
  const personalAgents = useQuery({ queryKey: personalAgentsKey,
    queryFn: () => agentService.listAgents(), enabled: hasSharedAgents || choosingAgent || shareStep?.kind === 'agent' })
  const personalAgentIds = new Set(personalAgents.data?.map(agent => agent.id) ?? [])
  const sharedAgentIds = new Set(agents.data?.map(agent => agent.id) ?? [])
  const candidates = personalAgents.data?.filter(agent => !agent.archived && !sharedAgentIds.has(agent.id)) ?? []
  useResourceSync(open ? null : { kind: 'environments' }, {
    sync: () => client.invalidateQueries({ queryKey: environmentsKey }), syncOn: name => name === 'changed',
  })
  const [receipt, setReceipt] = useState<{ name: string; shared: boolean }>()
  const change = useSpaceWrite(spaceId)
  const closeShare = () => { setShareStep(undefined); change.reset() }
  const openShare = (step: ShareStep) => { setReceipt(undefined); change.reset(); setShareStep(step) }
  const writeAgentShare = async (id: string, shared: boolean) => {
    await (shared ? shareChatSpaceAgent(spaceId, id) : unshareChatSpaceAgent(spaceId, id))
    // useSpaceWrite refreshes the space; the personal catalog also reports the share count.
    await Promise.all([
      client.invalidateQueries({ queryKey: queryKeys.agents.list }),
      client.invalidateQueries({ queryKey: personalAgentsKey }),
      client.invalidateQueries({ queryKey: ['thread-agent-identities', userId] }),
    ])
  }
  const confirmShare = () => {
    if (!confirmation) return
    const { asset, kind } = confirmation
    void change.run(() => kind === 'agent' ? writeAgentShare(asset.id, true) : shareChatSpaceEnvironment(spaceId, asset.id),
      () => { setReceipt({ name: asset.name, shared: true }); setShareStep(undefined) })
  }
  return <div className="chat-space-tree chat-space-space-fields">
    {environments.isPending && <StateBlock title={t('chatSpace.loading')} />}
    {environments.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
      action={<Button onClick={() => void environments.refetch()}>{t('shared.retry')}</Button>} />}
    {environments.isSuccess && (environments.data.length === 0 ? <StateBlock title={t('chatSpace.noEnvironments')}
      action={<Link className="btn-secondary is-compact" to="/settings/environments">{t('chatSpace.openEnvironmentSettings')}</Link>} /> :
      <ul className="chat-space-space-list">
        {environments.data.map(environment => {
          const owned = environment.ownerId === userId
          const status = environmentDisplayStatus(environment)
          return <li key={environment.id} className="chat-space-space-row">
            <div className="chat-space-space-asset">
              <span className="chat-space-space-name">{environment.name}</span>
              <div className="chat-space-space-actions">
                <Badge>{t(owned ? 'chatSpace.owned' : 'chatSpace.shared')}</Badge>
                {owned && <Badge>{t(environment.sharedInSpace ? 'chatSpace.shared' : 'chatSpace.none')}</Badge>}
                <Badge tone={status === 'READY' ? 'success' : 'neutral'}>{t(ENVIRONMENT_STATUS_LABEL_KEY[status])}</Badge>
                {open && <IdeOpenButton environment={environment} open={open} />}
              </div>
            </div>
            {owned && <EnvironmentActions name={environment.name} shared={environment.sharedInSpace}
              disabled={change.pending || environments.isFetching}
              share={() => openShare({ kind: 'environment', asset: environment })}
              unshare={() => {
                setReceipt(undefined)
                void change.run(() => unshareChatSpaceEnvironment(spaceId, environment.id),
                  () => setReceipt({ name: environment.name, shared: false }))
              }} />}
          </li>
        })}
      </ul>)}
    <section className="chat-space-space-fields">
      <h3 className="chat-space-shared-agents-title">{t('chatSpace.sharedAgents')}</h3>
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
            onClick={() => {
              setReceipt(undefined)
              void change.run(() => writeAgentShare(agent.id, false), () => setReceipt({ name: agent.name, shared: false }))
            }}>{t('chatSpace.unshare')}</Button>}
        </li>)}
      </ul>}
      <div><Button variant="secondary" size="compact" disabled={change.pending}
        onClick={() => openShare({ kind: 'chooseAgent' })}>{t('chatSpace.shareMyAgent')}</Button></div>
    </section>
    {receipt && <p role="status" className="chat-space-space-hint">{t(receipt.shared ? 'chatSpace.shareApplied' : 'chatSpace.unshareApplied', { name: receipt.name })}</p>}
    {Boolean(change.error) && !shareStep && <FieldError role="alert">{errorMessage(change.error, t)}</FieldError>}
    {shareStep && <Dialog role={confirmation ? 'alertdialog' : 'dialog'}
      title={confirmation ? t('chatSpace.shareAsset', { name: confirmation.asset.name }) : t('chatSpace.shareMyAgent')}
      ariaDescribedBy={confirmation ? sharePromptId : undefined}
      initialFocusSelector={confirmation ? '[data-autofocus]' : undefined} pending={change.pending} onClose={closeShare}>
      <div className="modal-body chat-space-space-fields">
        {choosingAgent && <>
          {(agents.isPending || personalAgents.isPending) && <StateBlock title={t('chatSpace.loading')} />}
          {(agents.isError || personalAgents.isError) && <StateBlock tone="danger" title={t('shared.requestFailed')}
            action={<Button onClick={() => {
              if (agents.isError) void agents.refetch()
              if (personalAgents.isError) void personalAgents.refetch()
            }}>{t('shared.retry')}</Button>} />}
          {agents.isSuccess && personalAgents.isSuccess && (candidates.length === 0
            ? <StateBlock title={t('chatSpace.noAgentsToShare')}
              action={<Link className="btn-secondary is-compact" to="/settings/agents">{t('chatSpace.openAgentSettings')}</Link>} />
            : <ul className="chat-space-space-list">
              {candidates.map(agent => <li key={agent.id} className="chat-space-agent-candidate">
                <Button variant="secondary" onClick={() => setShareStep({ kind: 'agent', asset: agent })}>{agent.name}</Button>
              </li>)}
            </ul>)}
        </>}
        {confirmation && <>
          <p id={sharePromptId} className="chat-space-space-hint">{t(confirmation.kind === 'environment' ? 'chatSpace.shareEnvironmentPrompt'
            : confirmation.asset.driver === 'local' ? 'chatSpace.shareLocalAgentPrompt' : 'chatSpace.shareBuiltinAgentPrompt')}</p>
          {Boolean(change.error) && <FieldError role="alert">{errorMessage(change.error, t)}</FieldError>}
        </>}
      </div>
      {confirmation && <div className="modal-footer">
        <Button variant="secondary" data-autofocus disabled={change.pending}
          onClick={confirmation.kind === 'agent' ? () => openShare({ kind: 'chooseAgent' }) : closeShare}>{t('shared.cancel')}</Button>
        <Button loading={change.pending} onClick={confirmShare}>{t('chatSpace.share')}</Button>
      </div>}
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
