import { formatAgentLabel } from '@/shared/lib/agent-label'
import { BorrowedAsset } from '@/platform/DirectSharing'
import { Link } from 'react-router'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { EnvironmentList, SpaceAssetOwnership } from './ide/EnvironmentList'
import type { OpenTarget } from '@/features/chat-space/pane-target'
import { chatSpaceAgentsQuery, chatSpaceEnvironmentsQuery, chatSpaceKeys } from '@/features/chat-space/queries'
import { SidebarSection } from '@/features/chat-space/SidebarSection'

export function SpaceEnvironments({ spaceId, userId, open }: {
  spaceId: string
  userId: string
  open?: OpenTarget
}) {
  const { t } = useI18n()
  const client = useQueryClient()
  const environments = useQuery(chatSpaceEnvironmentsQuery(spaceId))
  const agents = useQuery(chatSpaceAgentsQuery(spaceId))
  useResourceSync(open ? null : { kind: 'environments' }, {
    sync: () => client.invalidateQueries({ queryKey: chatSpaceKeys.environments(spaceId) }), syncOn: name => name === 'changed',
  })
  const back = { from: `/spaces/${spaceId}` }
  return <div className="chat-space-sections">
    <SidebarSection title={t('chatSpace.environments')} count={environments.data?.length}>
      {environments.isPending && <LoadingIndicator label={t('chatSpace.loading')} />}
      {environments.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
        action={<Button onClick={() => void environments.refetch()}>{t('shared.retry')}</Button>} />}
      {environments.isSuccess && (environments.data.length === 0 ? <>
        <p className="chat-space-section-note">{t('chatSpace.noEnvironments')}</p>
        <Link className="chat-space-section-link" to="/settings/environments" state={back}>{t('chatSpace.openEnvironmentSettings')}</Link>
      </> :
        <EnvironmentList spaceId={spaceId} environments={environments.data} userId={userId} open={open}
          actions={environment => environment.ownerId !== userId && <BorrowedAsset kind="environments"
            id={environment.id} name={environment.name} ownerId={environment.ownerId} />} />)}
    </SidebarSection>
    <SidebarSection title={t('chatSpace.agents')} count={agents.data?.length}>
      {agents.isPending && <LoadingIndicator label={t('chatSpace.loading')} />}
      {agents.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
        action={<Button onClick={() => void agents.refetch()}>{t('shared.retry')}</Button>} />}
      {agents.isSuccess && (agents.data.length === 0
        ? <p className="chat-space-section-note">{t('chatSpace.noAgents')}</p>
        : <ul className="environment-list" aria-label={t('chatSpace.agents')}>{agents.data.map(agent => {
          const owned = agent.ownerId === userId
          return <li className="environment-list__item" key={agent.id}>
            <div className="environment-list__summary">
              <div className="ui-list-row"><span className="ui-list-row-label" title={formatAgentLabel(agent.name, agent.environmentName)}>{formatAgentLabel(agent.name, agent.environmentName)}</span></div>
              <div className="environment-list__meta"><SpaceAssetOwnership owned={owned} /></div>
            </div>
            {!owned && <BorrowedAsset kind="agents" id={agent.id} ownerId={agent.ownerId}
              name={formatAgentLabel(agent.name, agent.environmentName)} ceiling={agent.cliPermissions} />}
          </li>
        })}</ul>)}
      <Link className="chat-space-section-link" to="/settings/agents" state={back}>{t('chatSpace.openAgentSettings')}</Link>
    </SidebarSection>
  </div>
}
