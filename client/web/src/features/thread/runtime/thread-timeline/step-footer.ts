import { asRecord } from './payload-json'
import { getString } from '@/shared/lib/value'

export function stepAgentLabel(start: unknown): string {
  return getString(asRecord(asRecord(start).settings).agentName)
}

/** Resolve only facts frozen at this step, never the current branch settings. */
export function stepModelLabel(start: unknown, metadata: unknown): string {
  const turn = asRecord(start)
  const meta = asRecord(metadata)
  const native = asRecord(meta.nativeStep)
  const model = asRecord(meta.model)
  const selected = asRecord(turn.executedSelection ?? asRecord(turn.settings).execution)
  const settings = asRecord(selected.settings)
  const chosen = getString(native.model) ? { name: native.model, effort: native.effort }
    : getString(model.modelName) ? { name: model.modelName, effort: model.effort ?? model.variant }
      : { name: settings.modelName ?? settings.model, effort: settings.effort ?? settings.variant }
  const name = getString(chosen.name)
  return name ? [name, getString(chosen.effort)].filter(Boolean).join(' · ') : ''
}
