import type { EnvironmentDTO } from '@/shared/api/generated/contracts'

const PRIMARY_CAPABILITIES = ['ide', 'file', 'exec', 'local-agent']

export function displayedEnvironmentCapabilities(environment: Pick<EnvironmentDTO, 'status' | 'capabilities'>) {
  const missing = environment.status === 'READY' ? environment.capabilities.filter(({ enabled }) => !enabled).map(({ name }) => name) : []
  return [...new Set([...PRIMARY_CAPABILITIES, ...missing])]
}
export type EnvironmentCapabilityState = 'available' | 'unavailable' | 'unknown'

/** An empty report is not a negative capability result; it means the connection has not supplied a manifest. */
export function environmentCapabilityState(
  environment: Pick<EnvironmentDTO, 'status' | 'capabilities'>,
  name: string,
): EnvironmentCapabilityState {
  if (environment.status !== 'READY' || environment.capabilities.length === 0) return 'unknown'
  const enabled = environment.capabilities.find((capability) => capability.name === name)?.enabled
  return enabled == null ? 'unknown' : enabled ? 'available' : 'unavailable'
}
