import { Archive } from 'lucide-react'
import { ResourceCardLayout, type ResourceCardRow } from '@/features/catalog/AiResourceCardLayout'
import { formatModelLabel } from '@/features/catalog/model-labels'
import { translate, useI18n } from '@/shared/i18n'
import type { AgentDTO, ModelDTO } from '@/shared/api/generated/contracts'

function formatEffectiveModel(model: ModelDTO | undefined, modelId: string, variant: string | null): string {
  if (!modelId) return translate('ai.catalog.card.modelUnconfigured')
  const label = model?.name ?? modelId
  if (model?.type === 'GROUP') return label
  const override = variant?.trim()
  if (override) return formatModelLabel(label, override)
  const defaultVariant = model?.type === 'MODEL' ? model.config.defaultVariant?.trim() : ''
  return defaultVariant
    ? `${formatModelLabel(label, defaultVariant)}${translate('ai.catalog.card.modelDefaultSuffix')}`
    : `${label} · ${translate('ai.catalog.card.unknownVariant')}`
}

export function AgentResourceCard({
  agent,
  models = [],
  onEdit,
  onDelete,
  deletePending,
}: {
  agent: AgentDTO
  models?: ModelDTO[]
  onEdit: () => void
  onDelete: () => void
  deletePending: boolean
}) {
  const { t } = useI18n()
  const model = models.find((item) => item.id === agent.defaultModelId)
  const rows: ResourceCardRow[] = [
    [t('ai.catalog.form.agentDriver'), agent.driver],
    [t('ai.catalog.card.effectiveModel'), formatEffectiveModel(model, agent.defaultModelId ?? '', agent.variant ?? null)],
  ]
  if (agent.runtime) rows.push([t('ai.catalog.form.agentRuntime'), agent.runtime])
  if (agent.model) rows.push([t('ai.catalog.form.agentModel'), agent.model])
  if (agent.tools.length) rows.push({ label: t('ai.catalog.form.agentTools'), tags: agent.tools, limit: 2 })
  if (agent.skills.length) rows.push({ label: t('ai.catalog.form.agentSkills'), tags: agent.skills, limit: 2 })
  if (agent.subagentIds.length) rows.push({ label: t('ai.catalog.form.agentSubagents'), tags: agent.subagentIds, limit: 2 })

  return (
    <ResourceCardLayout
      icon="agent"
      title={agent.name}
      subtitle={agent.description || agent.systemPrompt || agent.name}
      badge={agent.archived ? t('ai.catalog.card.agentArchived') : undefined}
      rows={rows}
      onEdit={agent.archived ? undefined : onEdit}
      onDelete={agent.archived ? undefined : onDelete}
      deletePending={deletePending}
      deleteLabel={t('ai.catalog.action.archive')}
      deleteIcon={Archive}
      deleteAriaLabel={`${t('ai.catalog.action.archive')} ${agent.name}`}
    />
  )
}
