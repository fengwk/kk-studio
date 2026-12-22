import { formatAgentLabel } from '@/shared/lib/agent-label'
import { asRecord } from './payload-json'
import { getString } from '@/shared/lib/value'

export function stepAgentLabel(start: unknown): string {
  const settings = asRecord(asRecord(start).settings)
  return formatAgentLabel(getString(settings.agentName), getString(settings.agentEnvironmentName))
}

/** Resolve only facts frozen at this step, never the current branch settings. */
function builtinModelName(turn: Record<string, unknown>, meta: Record<string, unknown>, selectedName: string): string {
  const model = asRecord(meta.model)
  const executed = getString(model.modelName)
  if (!executed || !executed.includes(':')) return selectedName
  const identity = asRecord(turn.identity)
  const agent = asRecord(identity.agent)
  const parameters = asRecord(JSON.parse(typeof agent.effectiveParameters === 'string' ? agent.effectiveParameters : '{}'))
  const frozen = asRecord(parameters.model)
  const [ownerId, modelId] = executed.split(':')
  const members = Array.isArray(frozen.members) ? frozen.members.map(asRecord) : []
  const member = members.find(item => getString(item.ownerId) === ownerId && getString(item.modelId) === modelId)
  return getString(member?.name) || selectedName
}

export function stepModelLabel(start: unknown, metadata: unknown): string {
  const turn = asRecord(start)
  const meta = asRecord(metadata)
  const native = asRecord(meta.nativeStep)
  const model = asRecord(meta.model)
  const selected = asRecord(turn.executedSelection ?? asRecord(turn.settings).execution)
  const settings = asRecord(selected.settings)
  const selectedName = getString(settings.modelName ?? settings.model)
  const chosen = getString(native.model) ? { name: native.model, effort: getString(native.effort) }
    : selectedName ? { name: builtinModelName(turn, meta, selectedName), effort: getString(model.variant) || getString(settings.effort) || getString(settings.variant) }
      : { name: '', effort: '' }
  const name = getString(chosen.name)
  return name ? [name, getString(chosen.effort)].filter(Boolean).join(' · ') : ''
}
