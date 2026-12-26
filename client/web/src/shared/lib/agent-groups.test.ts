import { describe, expect, it } from 'vitest'
import { agentSelectOptions, groupAgents } from './agent-groups'
import type { AgentDTO, EnvironmentDTO } from '@/shared/api/generated/contracts'
const environment = (id: string, ready: boolean) => ({ id, name: id, status: ready ? 'READY' : 'OFFLINE' }) as EnvironmentDTO
const agent = (id: string, environmentId?: string) => ({ id, name: id, driver: environmentId ? 'local' : 'builtin', environmentId }) as AgentDTO

describe('groupAgents', () => {
  it('orders built-in, online, offline and unavailable groups and sorts names', () => {
    const groups = groupAgents([agent('z'), agent('a'), agent('one', 'z'), agent('two', 'a'), agent('local', 'offline'), agent('lost', 'deleted')], [environment('offline', false), environment('z', true), environment('a', true), environment('empty', false)])
    expect(groups.map(g => g.id)).toEqual(['builtin', 'a', 'z', 'offline', 'unavailable'])
    expect(groups[0].agents.map(a => a.name)).toEqual(['a', 'z'])
    expect(groups.at(-1)?.agents.map(a => a.id)).toEqual(['lost'])
  })
  it('omits groups without agents', () => {
    expect(groupAgents([agent('local', 'a')], [environment('a', true), environment('b', true)]).map(g => g.id)).toEqual(['a'])
  })
})

it('uses IDs, environment labels and ownership only for duplicates within a group', () => {
  const options = agentSelectOptions([
    { ...agent('one', 'a'), name: 'pi', environmentName: 'archlinux' },
    { ...agent('two', 'b'), name: 'pi', environmentName: 'debian', environmentReady: false },
    { ...agent('three', 'a'), name: 'pi', environmentName: 'archlinux' },
    agent('builtin'), agent('lost', 'missing'),
  ], [{ id: 'a', name: 'archlinux', status: 'READY' }], { builtin: '内置', unavailable: '不可用', ownership: a => a.id === 'one' ? '我的' : '共享' })
  expect(options.map(o => o.value)).toEqual(['builtin', 'one', 'three', 'two', 'lost'])
  expect(options.map(o => o.label)).toEqual(['builtin', 'pi (我的)', 'pi (共享)', 'pi', 'lost'])
  expect(options[1].triggerLabel).toBe('pi · archlinux')
  expect(options[3].group?.ready).toBe(false)
})
