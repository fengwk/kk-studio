import { AgentResourceCard } from '@/features/catalog/AiAgentResourceCard'
import { ModelResourceCard } from '@/features/catalog/AiModelResourceCard'
import { ProviderResourceCard } from '@/features/catalog/AiProviderResourceCard'
import { ResourceGrid } from '@/shared/ui/cards/ResourceGrid'
import { CreateCard } from '@/shared/ui/feedback/CreateCard'
import { useI18n } from '@/shared/i18n'
import type { AgentDTO, ModelDTO, ProviderDTO } from '@/shared/api/generated/contracts'

export function AgentsPanel({
  agents,
  models = [],
  deletePending,
  restorePending,
  onRestore,
  onCreate,
  onEdit,
  onDelete,
}: {
  agents: AgentDTO[]
  models?: ModelDTO[]
  deletePending: boolean
  restorePending: boolean
  onRestore: (agent: AgentDTO) => void
  onCreate: () => void
  onEdit: (agent: AgentDTO) => void
  onDelete: (agent: AgentDTO) => void
}) {
  const { t } = useI18n()
  return (
    <ResourceGrid>
      <CreateCard
        title={t('ai.catalog.createAgent')}
        subtitle={t('ai.catalog.createAgentDescription')}
        onClick={onCreate}
      />
      {agents.map((agent) => (
        <AgentResourceCard
          key={agent.id}
          agent={agent}
          models={models}
          onEdit={() => onEdit(agent)}
          onDelete={() => onDelete(agent)}
          onRestore={() => onRestore(agent)}
          restorePending={restorePending}
          deletePending={deletePending}
        />
      ))}
    </ResourceGrid>
  )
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
  return (
    <ResourceGrid>
      <CreateCard
        title={t('ai.catalog.createModel')}
        subtitle={t('ai.catalog.createModelDescription')}
        onClick={onCreate}
      />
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
  return (
    <ResourceGrid>
      <CreateCard
        title={t('ai.catalog.createProvider')}
        subtitle={t('ai.catalog.createProviderDescription')}
        onClick={onCreate}
      />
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
