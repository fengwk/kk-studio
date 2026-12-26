import { useState } from 'react'
import { AgentPermissionNote } from '@/features/catalog/AgentPermissionNote'
import { agentPermissionMode } from '@/features/catalog/agent-permissions'
import { useLocalPermissionMode } from '@/features/catalog/useLocalPermissionMode'
import { formatAgentLabel } from '@/shared/lib/agent-label'
import { Share2 } from 'lucide-react'
import { AgentSpaceSharingDialog } from './AgentSpaceSharingDialog'
import { Button } from '@/shared/ui/controls/Button'
import { ResourceCardLayout, type ResourceCardRow } from '@/features/catalog/AiResourceCardLayout'
import { formatModelLabel } from '@/features/catalog/model-labels'
import { translate, useI18n } from '@/shared/i18n'
import type { AgentDTO, EnvironmentDTO, ModelDTO } from '@/shared/api/generated/contracts'

const PENDING_NAME = '…'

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
  agentNames,
  skillNames,
  models = [],
  environments = [],
  onEdit,
  onDelete,
  deletePending,
}: {
  agent: AgentDTO
  agentNames?: ReadonlyMap<string, string>
  /** null 表示对应目录尚未读到：此时只占位，不展示内部 ID。 */
  skillNames?: ReadonlyMap<string, string> | null
  models?: ModelDTO[] | null
  environments?: EnvironmentDTO[]
  onEdit: () => void
  onDelete: () => void
  deletePending: boolean
}) {
  const { t } = useI18n()
  const [sharing, setSharing] = useState(false)
  const model = models?.find((item) => item.id === agent.defaultModelId)
  const environmentId = agent.driver === 'local' ? agent.environmentId ?? null : null
  const environment = environmentId ? environments.find((item) => item.id === environmentId) : undefined
  const permission = useLocalPermissionMode(
    environmentId,
    agent.runtime,
    environment ? environment.status === 'READY' : agent.environmentReady === true,
  )
  const label = formatAgentLabel(agent.name, environment?.name)
  const rows: ResourceCardRow[] = [
    [t('ai.catalog.form.agentDriver'), agent.driver],
    [t('ai.catalog.card.effectiveModel'), agent.driver === 'local'
      ? agent.model || t('ai.runtime.composer.localRuntimeDefault')
      : models == null && agent.defaultModelId ? PENDING_NAME
      : formatEffectiveModel(model, agent.defaultModelId ?? '', agent.variant ?? null)],
    [t('ai.catalog.card.sharedSpaces'), String(agent.sharedSpaceCount)],
  ]
  if (agent.driver === 'local' && agentPermissionMode(agent.launchArgs, permission)) {
    rows.push([
      t('ai.catalog.permission.label'),
      <AgentPermissionNote args={agent.launchArgs} probed={permission} />,
    ])
  }
  if (agent.runtime) rows.push([t('ai.catalog.form.agentRuntime'), agent.runtime])
  if (agent.tools.length) rows.push({ label: t('ai.catalog.form.agentTools'), tags: agent.tools, limit: 2 })
  if (agent.skillIds.length) {
    rows.push(skillNames === null
      ? [t('ai.catalog.form.agentSkills'), PENDING_NAME]
      : { label: t('ai.catalog.form.agentSkills'), tags: agent.skillIds.map(id => skillNames?.get(id) ?? id), limit: 2 })
  }
  if (agent.subagentIds.length) rows.push({ label: t('ai.catalog.form.agentSubagents'), tags: agent.subagentIds.map(id => agentNames?.get(id) ?? id), limit: 2 })

  return <>
    <ResourceCardLayout
      icon="agent"
      title={agent.name}
      subtitle={agent.description || agent.systemPrompt || label}
      rows={rows}
      extraAction={<Button variant="secondary" size="compact"
        aria-label={t('chatSpace.agentSharingTitle', { name: label })} onClick={() => setSharing(true)}>
        <Share2 aria-hidden="true" />{t('chatSpace.agentSharing')}
      </Button>}
      onEdit={onEdit}
      onDelete={onDelete}
      deletePending={deletePending}
    />
    {sharing && <AgentSpaceSharingDialog agent={agent} environmentName={environment?.name} onClose={() => setSharing(false)} />}
  </>
}
