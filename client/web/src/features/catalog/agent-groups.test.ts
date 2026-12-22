import { describe, expect, it } from 'vitest'
import { groupAgents } from './agent-groups'
import type { AgentDTO, EnvironmentDTO } from '@/shared/api/generated/contracts'
const environment = (id: string, ready: boolean) => ({ id, name: id, ready }) as EnvironmentDTO
const agent = (id: string, environmentId?: string) => ({ id, name: id, driver: environmentId ? 'local' : 'builtin', environmentId }) as AgentDTO

describe('groupAgents', () => {
  it('orders built-in, online, offline and unavailable groups and sorts names', () => {
    const groups = groupAgents([agent('z'), agent('a'), agent('local', 'offline'), agent('lost', 'deleted')], [environment('offline', false), environment('z', true), environment('a', true), environment('empty', false)])
    expect(groups.map(g => g.id)).toEqual(['builtin', 'a', 'z', 'offline', 'unavailable'])
    expect(groups[0].agents.map(a => a.name)).toEqual(['a', 'z'])
    expect(groups.at(-1)?.agents.map(a => a.id)).toEqual(['lost'])
  })
  it('hides every empty group during search', () => {
    expect(groupAgents([], [environment('online', true)], true)).toEqual([])
    expect(groupAgents([], []) .map(g => g.id)).toEqual(['builtin'])
  })
})
