import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { MoreHorizontal } from 'lucide-react'
import type { ChatSpaceAssetDTO } from '@/shared/api/generated/contracts'
import { useResourceSync } from '@/shared/app-events/useResourceSync'
import { agentService } from '@/shared/api/agent-service'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { Badge } from '@/shared/ui/data/Badge'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { Menu } from '@/shared/ui/overlays/Menu'
import { workspaceKeys } from './queries'
import { useSpaceWrite } from './useSpaceWrite'
import { listChatSpaceAgents, listChatSpaceEnvironments, shareChatSpaceEnvironment, unshareChatSpaceAgent, unshareChatSpaceEnvironment } from './workspace-api'

export function SpaceEnvironments({ spaceId, userId }: { spaceId: string; userId: string }) {
  const { t } = useI18n()
  const client = useQueryClient()
  const environmentsKey = [...workspaceKeys.space(spaceId), 'environments']
  const agentsKey = [...workspaceKeys.space(spaceId), 'agents']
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
  return <div className="workspace-tree workspace-space-fields">
    {environments.isPending && <StateBlock title={t('workspace.loading')} />}
    {environments.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
      action={<Button onClick={() => void environments.refetch()}>{t('shared.retry')}</Button>} />}
    {environments.isSuccess && (environments.data.length === 0 ? <StateBlock title={t('workspace.noEnvironments')} /> :
      <ul className="workspace-space-list">
        {environments.data.map(environment => {
          const owned = environment.ownerId === userId
          return <li key={environment.id} className="workspace-space-row">
            <div className="workspace-space-asset">
              <span className="workspace-space-name">{environment.name}</span>
              <div className="workspace-space-actions">
                <Badge>{t(owned ? 'workspace.owned' : 'workspace.shared')}</Badge>
                {owned && <Badge>{t(environment.sharedInSpace ? 'workspace.shared' : 'workspace.none')}</Badge>}
                <Badge tone={environment.online ? 'success' : 'neutral'}>{t(environment.online ? 'workspace.online' : 'workspace.offline')}</Badge>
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
    {agents.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
      action={<Button onClick={() => void agents.refetch()}>{t('shared.retry')}</Button>} />}
    {hasSharedAgents && personalAgents.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
      action={<Button onClick={() => void personalAgents.refetch()}>{t('shared.retry')}</Button>} />}
    {agents.isSuccess && agents.data.length > 0 && <section>
      <h3>{t('workspace.sharedAgents')}</h3>
      <ul className="workspace-space-list">
        {agents.data.map(agent => <li key={agent.id} className="workspace-space-row">
          <span className="workspace-space-name">{agent.name}</span>
          {personalAgentIds.has(agent.id) && <Button variant="secondary" size="compact" disabled={change.pending || agents.isFetching || personalAgents.isFetching}
            onClick={() => void change.run(() => unshareChatSpaceAgent(spaceId, agent.id))}>{t('workspace.unshare')}</Button>}
        </li>)}
      </ul>
    </section>}
    {receipt && <p role="status" className="workspace-space-hint">{t(receipt.shared ? 'workspace.shareApplied' : 'workspace.unshareApplied', { name: receipt.name })}</p>}
    {Boolean(change.error) && !confirmation && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
    {confirmation && <Dialog role="alertdialog" title={t('workspace.shareEnvironment', { name: confirmation.name })}
      pending={change.pending} onClose={() => { setConfirmation(undefined); change.reset() }}>
      <div className="modal-body workspace-space-fields">
        <p className="workspace-space-hint">{t('workspace.shareEnvironmentPrompt')}</p>
        {Boolean(change.error) && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
      </div>
      <div className="modal-footer">
        <Button variant="secondary" data-autofocus disabled={change.pending}
          onClick={() => { setConfirmation(undefined); change.reset() }}>{t('shared.cancel')}</Button>
        <Button loading={change.pending} onClick={() => void change.run(() => shareChatSpaceEnvironment(spaceId, confirmation.id),
          () => { setReceipt({ name: confirmation.name, shared: true }); setConfirmation(undefined) })}>{t('workspace.share')}</Button>
      </div>
    </Dialog>}
  </div>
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
  return <div className="workspace-row-menu" ref={host}>
    <IconButton className="workspace-touch" label={t('workspace.actions', { name })} size="compact"
      aria-haspopup="menu" aria-expanded={Boolean(anchor)} disabled={disabled}
      onClick={event => setAnchor(anchor ? undefined : event.currentTarget)}><MoreHorizontal /></IconButton>
    {anchor && <Menu returnFocusTo={anchor} onClose={() => setAnchor(undefined)} items={[
      shared
        ? { label: t('workspace.unshare'), disabled, onSelect: unshare }
        : { label: t('workspace.share'), disabled, onSelect: share },
    ]} />}
  </div>
}
