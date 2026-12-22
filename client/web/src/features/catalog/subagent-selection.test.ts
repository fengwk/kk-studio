import { describe, expect, it } from 'vitest'
import { subagentSelectionIssue } from './subagent-selection'
const agent = (id: string, name = id, environmentId: string | null = null) => ({ id, name, environmentId, driver: environmentId ? 'local' : 'builtin' })
describe('subagentSelectionIssue', () => {
  it('rejects self by UUID, not name', () => {
    expect(subagentSelectionIssue(agent('a'), [], 'a')).toBe('self')
    expect(subagentSelectionIssue(agent('b', 'a'), [], 'a')).toBeNull()
  })
  it('normalizes names and ignores the selected candidate itself', () => {
    const candidate = agent('a', ' ＰＩ ')
    expect(subagentSelectionIssue(candidate, [agent('b', 'pi')], undefined)).toBe('duplicate')
    expect(subagentSelectionIssue(candidate, [candidate], undefined)).toBeNull()
  })
})
