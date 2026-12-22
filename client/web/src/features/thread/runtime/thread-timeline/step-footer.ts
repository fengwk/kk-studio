import { formatAgentLabel } from '@/shared/lib/agent-label'
import { asRecord } from './payload-json'
import { getString } from '@/shared/lib/value'

export function stepAgentLabel(start: unknown): string {
  const settings = asRecord(asRecord(start).settings)
  return formatAgentLabel(getString(settings.agentName), getString(settings.agentEnvironmentName))
}

/** Resolve only facts frozen at this step, never the current branch settings. */
export function stepModelLabel(start: unknown, metadata: unknown): string {
  const turn = asRecord(start)
  const meta = asRecord(metadata)
  const native = asRecord(meta.nativeStep)
  const model = asRecord(meta.model)
  const selected = asRecord(turn.executedSelection ?? asRecord(turn.settings).execution)
  const settings = asRecord(selected.settings)
  const selectedName = getString(settings.modelName ?? settings.model)
  const chosen = getString(native.model) ? { name: native.model, effort: getString(native.effort) }
    : selectedName ? { name: getString(asRecord(turn.modelNames)[getString(model.modelName) ?? '']) || selectedName, effort: getString(model.variant) || getString(settings.effort) || getString(settings.variant) }
      : { name: '', effort: '' }
  const name = getString(chosen.name)
  return name ? [name, getString(chosen.effort)].filter(Boolean).join(' · ') : ''
}
