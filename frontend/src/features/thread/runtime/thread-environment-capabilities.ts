import type { EnvironmentSummaryDTO } from '@/shared/api/generated/contracts'

export type ThreadEnvironmentCapability = 'file' | 'local-agent'
export type ThreadEnvironmentCapabilityState = 'available' | 'unavailable' | 'unknown'

/** Empty and offline reports do not establish that a capability is unavailable. */
export function threadEnvironmentCapabilityState(
  environment: EnvironmentSummaryDTO | undefined,
  name: ThreadEnvironmentCapability,
): ThreadEnvironmentCapabilityState {
  if (environment == null || !environment.ready || environment.capabilities.length === 0) {
    return 'unknown'
  }
  return environment.capabilities.some(capability => capability.name === name && capability.enabled)
    ? 'available'
    : 'unavailable'
}
