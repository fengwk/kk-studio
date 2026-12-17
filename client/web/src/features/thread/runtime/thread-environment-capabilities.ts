import type { EnvironmentCapabilityDTO } from '@/shared/api/generated/contracts'

export type ThreadEnvironmentCapability = 'file' | 'local-agent'
export type ThreadEnvironmentCapabilityState = 'available' | 'unavailable' | 'unknown'

/** Empty and offline reports do not establish that a capability is unavailable. */
export function threadEnvironmentCapabilityState(
  environment: { ready: boolean; capabilities?: EnvironmentCapabilityDTO[] | null } | null | undefined,
  name: ThreadEnvironmentCapability,
): ThreadEnvironmentCapabilityState {
  if (environment == null || !environment.ready || environment.capabilities == null || environment.capabilities.length === 0) {
    return 'unknown'
  }
  const enabled = environment.capabilities.find(capability => capability.name === name)?.enabled
  return enabled == null ? 'unknown' : enabled ? 'available' : 'unavailable'
}
