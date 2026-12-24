import { translate } from '@/shared/i18n'

/** Display identity outside environment groups; a missing name means the Agent was deleted. */
export function formatAgentLabel(name: string | null | undefined, environmentName?: string | null): string {
  const resolved = name?.trim() ?? ''
  if (!resolved) {
    return translate('ai.runtime.agent.deleted')
  }
  return environmentName ? `${resolved} · ${environmentName}` : resolved
}
