import { describe, expect, it } from 'vitest'
import { formatAgentLabel } from './agent-label'

describe('formatAgentLabel', () => {
  it('qualifies a local Agent with its environment name', () => {
    expect(formatAgentLabel('pi', 'archlinux')).toBe('pi · archlinux')
    expect(formatAgentLabel('pi', 'mi-ubuntu')).toBe('pi · mi-ubuntu')
  })

  it('keeps builtin and historical names without an environment unchanged', () => {
    expect(formatAgentLabel('Assistant')).toBe('Assistant')
    expect(formatAgentLabel('Assistant', null)).toBe('Assistant')
    expect(formatAgentLabel('old name', '')).toBe('old name')
  })
})
