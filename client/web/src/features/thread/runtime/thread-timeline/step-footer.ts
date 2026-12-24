import { formatAgentLabel } from '@/shared/lib/agent-label'
import { formatModelLabel } from '@/features/catalog'
import { asRecord } from './payload-json'
import { getString } from '@/shared/lib/value'

export function stepAgentLabel(start: unknown): string {
  const settings = asRecord(asRecord(start).settings)
  if (!Object.hasOwn(settings, 'agentName')) {
    return ''
  }
  const name = typeof settings.agentName === 'string' ? settings.agentName : null
  return formatAgentLabel(name)
}

/** Resolve only facts frozen at this step, never the current branch settings. */
export function stepModelLabel(metadata: unknown, replyModelName: string | null | undefined): string {
  const native = asRecord(asRecord(metadata).nativeStep)
  const nativeModel = getString(native.model)
  if (nativeModel) {
    return [nativeModel, getString(native.effort)].filter(Boolean).join(' · ')
  }
  if (replyModelName === undefined) {
    return ''
  }
  return formatModelLabel(replyModelName)
}
