import { groupAgents } from './agent-groups'
import { Button } from '@/shared/ui/controls/Button'
import { Boxes, Cable } from 'lucide-react'
import { CatalogEmptyState } from './CatalogEmptyState'
import { AgentResourceCard } from '@/features/catalog/AiAgentResourceCard'
import { ModelResourceCard } from '@/features/catalog/AiModelResourceCard'
import { ProviderResourceCard } from '@/features/catalog/AiProviderResourceCard'
import { ResourceGrid } from '@/shared/ui/cards/ResourceGrid'
import { useI18n } from '@/shared/i18n'
import type { AgentDTO, EnvironmentDTO, ModelDTO, ProviderDTO } from '@/shared/api/generated/contracts'

export function AgentsPanel({
  agents,
  searching = false,
  agentNames,
  models = [],
  environments = [],
  deletePending,
  onCreate,
  onEdit,
  onDelete,
}: {
  searching?: boolean
  agents: AgentDTO[]
  agentNames?: ReadonlyMap<string, string>
  models?: ModelDTO[]
  environments?: EnvironmentDTO[]
  deletePending: boolean
  onCreate: (environmentId?: string) => void
  onEdit: (agent: AgentDTO) => void
  onDelete: (agent: AgentDTO) => void
}) {
  const { t } = useI18n()
  return <div style={{ display: 'grid', gap: '1.5rem' }}>
    {groupAgents(agents, environments, searching).map(group => <section key={group.id} aria-label={group.name || t(group.id === 'builtin' ? 'ai.catalog.group.builtin' : 'ai.catalog.form.environmentUnavailable')}>
      <header style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: '0.5rem', marginBottom: '0.75rem' }}>
        <h2 style={{ margin: 0, fontSize: '1rem', overflowWrap: 'anywhere' }}>{group.name || t(group.id === 'builtin' ? 'ai.catalog.group.builtin' : 'ai.catalog.form.environmentUnavailable')}</h2>
        {group.ready !== null && <span role="img" aria-label={t(group.ready ? 'ai.catalog.group.online' : 'ai.catalog.form.environmentOffline')} style={{ color: group.ready ? 'var(--color-success, green)' : 'var(--color-text-muted, gray)' }}>●</span>}
        {group.id !== 'unavailable' && <Button variant="secondary" size="compact" onClick={() => onCreate(group.id === 'builtin' ? undefined : group.id)}>{t('ai.catalog.createAgent')}</Button>}
      </header>
      {group.id === 'unavailable' && <p>{t('ai.catalog.group.rebind')}</p>}
      <ResourceGrid>{group.agents.map(agent => <AgentResourceCard key={agent.id} agent={agent} agentNames={agentNames} models={models} environments={environments} onEdit={() => onEdit(agent)} onDelete={() => onDelete(agent)} deletePending={deletePending} />)}</ResourceGrid>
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
  if (models.length === 0) return <CatalogEmptyState icon={Boxes} title={t('ai.catalog.emptyModel')}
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
  if (providers.length === 0) return <CatalogEmptyState icon={Cable} title={t('ai.catalog.emptyProvider')}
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
