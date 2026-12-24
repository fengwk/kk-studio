import { groupAgents } from '@/shared/lib/agent-groups'
import './ai-console-panels.css'
import { Bot, Boxes, Cable } from 'lucide-react'
import { ResourceEmptyState } from '@/shared/ui/cards/ResourceEmptyState'
import { AgentResourceCard } from '@/features/catalog/AiAgentResourceCard'
import { ModelResourceCard } from '@/features/catalog/AiModelResourceCard'
import { ProviderResourceCard } from '@/features/catalog/AiProviderResourceCard'
import { ResourceGrid } from '@/shared/ui/cards/ResourceGrid'
import { useI18n } from '@/shared/i18n'
import type { AgentDTO, EnvironmentDTO, ModelDTO, ProviderDTO } from '@/shared/api/generated/contracts'

export function AgentsPanel({
  agents,
  agentNames,
  skillNames,
  models = [],
  environments = [],
  deletePending,
  onCreate,
  onEdit,
  onDelete,
}: {
  agents: AgentDTO[]
  agentNames?: ReadonlyMap<string, string>
  skillNames?: ReadonlyMap<string, string> | null
  models?: ModelDTO[] | null
  environments?: EnvironmentDTO[]
  deletePending: boolean
  onCreate: () => void
  onEdit: (agent: AgentDTO) => void
  onDelete: (agent: AgentDTO) => void
}) {
  const { t } = useI18n()
  if (agents.length === 0) return <ResourceEmptyState icon={Bot} title={t('ai.catalog.emptyAgent')}
    description={t('ai.catalog.emptyAgentHint')} action={t('ai.catalog.createAgent')} onCreate={onCreate} />
  return <div className="agent-groups">
    {groupAgents(agents, environments).map(group => <section key={group.id} aria-label={group.name || t(group.id === 'builtin' ? 'ai.catalog.group.builtin' : 'ai.catalog.form.environmentUnavailable')}>
      <header className="agent-group-header">
        <h2 className="agent-group-title">{group.name || t(group.id === 'builtin' ? 'ai.catalog.group.builtin' : 'ai.catalog.form.environmentUnavailable')}</h2>
        {group.ready !== null && <span role="img" aria-label={t(group.ready ? 'ai.catalog.group.online' : 'ai.catalog.form.environmentOffline')} className={`agent-group-status${group.ready ? ' is-online' : ''}`}>●</span>}
      </header>
      {group.id === 'unavailable' && <p>{t('ai.catalog.group.rebind')}</p>}
      <ResourceGrid>{group.agents.map(agent => <AgentResourceCard key={agent.id} agent={agent} agentNames={agentNames} skillNames={skillNames} models={models} environments={environments} onEdit={() => onEdit(agent)} onDelete={() => onDelete(agent)} deletePending={deletePending} />)}</ResourceGrid>
    </section>)}
  </div>
}

export function ModelsPanel({
  models,
  deletePending,
  onCreate,
  onEdit,
  onDelete,
}: {
  models: ModelDTO[]
  deletePending: boolean
  onCreate: () => void
  onEdit: (model: ModelDTO) => void
  onDelete: (model: ModelDTO) => void
}) {
  const { t } = useI18n()
  if (models.length === 0) return <ResourceEmptyState icon={Boxes} title={t('ai.catalog.emptyModel')}
    description={t('ai.catalog.emptyModelHint')} action={t('ai.catalog.createModel')} onCreate={onCreate} />
  return (
    <ResourceGrid>
      {models.map((model) => (
        <ModelResourceCard
          key={model.name}
          model={model}
          onEdit={() => onEdit(model)}
          onDelete={() => onDelete(model)}
          deletePending={deletePending}
        />
      ))}
    </ResourceGrid>
  )
}

export function ProvidersPanel({
  providers,
  deletePending,
  onCreate,
  onEdit,
  onDelete,
}: {
  providers: ProviderDTO[]
  deletePending: boolean
  onCreate: () => void
  onEdit: (provider: ProviderDTO) => void
  onDelete: (provider: ProviderDTO) => void
}) {
  const { t } = useI18n()
  if (providers.length === 0) return <ResourceEmptyState icon={Cable} title={t('ai.catalog.emptyProvider')}
    description={t('ai.catalog.emptyProviderHint')} action={t('ai.catalog.createProvider')} onCreate={onCreate} />
  return (
    <ResourceGrid>
      {providers.map((provider) => (
        <ProviderResourceCard
          key={provider.name}
          provider={provider}
          onEdit={() => onEdit(provider)}
          onDelete={() => onDelete(provider)}
          deletePending={deletePending}
        />
      ))}
    </ResourceGrid>
  )
}
