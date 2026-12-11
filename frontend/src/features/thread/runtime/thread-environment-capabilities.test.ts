import { describe, expect, it } from 'vitest'
import type { EnvironmentSummaryDTO } from '@/shared/api/generated/contracts'
import { threadEnvironmentCapabilityState } from './thread-environment-capabilities'

function summary(overrides: Partial<EnvironmentSummaryDTO> = {}): EnvironmentSummaryDTO {
  return {
    id: 'environment-1',
    name: 'Owner environment',
    status: 'READY',
    ready: true,
    capabilities: [],
    ...overrides,
  }
}

describe('thread environment capabilities', () => {
  it('preserves unknown when no usable capability manifest is available', () => {
    expect(threadEnvironmentCapabilityState(undefined, 'file')).toBe('unknown')
    expect(threadEnvironmentCapabilityState(summary(), 'file')).toBe('unknown')
    expect(threadEnvironmentCapabilityState(summary({ ready: false, capabilities: [{ name: 'file', enabled: false }] }), 'file'))
      .toBe('unknown')
  })

  it('distinguishes enabled and explicitly unsupported capabilities', () => {
    expect(threadEnvironmentCapabilityState(summary({ capabilities: [{ name: 'file', enabled: true }] }), 'file'))
      .toBe('available')
    expect(threadEnvironmentCapabilityState(summary({ capabilities: [{ name: 'exec', enabled: true }] }), 'file'))
      .toBe('unavailable')
    expect(threadEnvironmentCapabilityState(summary({ capabilities: [{ name: 'local-agent', enabled: false }] }), 'local-agent'))
      .toBe('unavailable')
  })
})
