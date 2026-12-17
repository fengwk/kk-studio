import { describe, expect, it } from 'vitest'
import type { ChatSpaceEnvironmentDTO } from '@/shared/api/generated/contracts'
import { threadEnvironmentCapabilityState } from './thread-environment-capabilities'

function environment(overrides: Partial<ChatSpaceEnvironmentDTO> = {}): ChatSpaceEnvironmentDTO {
  return {
    id: 'environment-1',
    name: 'Space environment',
    ownerId: 'owner-1',
    sharedInSpace: true,
    status: 'READY',
    ready: true,
    statusExpiresAt: null,
    capabilities: [],
    ...overrides,
  }
}

describe('thread environment capabilities', () => {
  it('preserves unknown when no usable capability manifest is available', () => {
    expect(threadEnvironmentCapabilityState(undefined, 'file')).toBe('unknown')
    expect(threadEnvironmentCapabilityState(environment(), 'file')).toBe('unknown')
    expect(threadEnvironmentCapabilityState({ ready: true, capabilities: null }, 'file')).toBe('unknown')
    expect(threadEnvironmentCapabilityState(environment({ ready: false, capabilities: [{ name: 'file', enabled: false }] }), 'file'))
      .toBe('unknown')
  })

  it('distinguishes enabled and explicitly unsupported capabilities', () => {
    expect(threadEnvironmentCapabilityState(environment({ capabilities: [{ name: 'file', enabled: true }] }), 'file'))
      .toBe('available')
    expect(threadEnvironmentCapabilityState(environment({ capabilities: [{ name: 'exec', enabled: true }] }), 'file'))
      .toBe('unknown')
    expect(threadEnvironmentCapabilityState(environment({ capabilities: [{ name: 'local-agent', enabled: false }] }), 'local-agent'))
      .toBe('unavailable')
  })
})
