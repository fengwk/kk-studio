import { describe, expect, it } from 'vitest'
import { stepAgentLabel, stepModelLabel } from './step-footer'
import { projectDurableEntry } from './entry-projection'
import type { EntryProjectionContext } from './entry-projection-context'
import type { DialogueMessage } from './thread-timeline-types'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'

const start = {
  controlId: 'turn',
  settings: {
    agentId: 'agent-1',
    agentName: 'Coder',
    execution: null,
    modelName: 'agent-default',
    variant: null,
  },
}

describe('step labels', () => {
  it('uses the frozen native metadata or the reply modelName without consulting branch settings', () => {
    expect(stepAgentLabel(start)).toBe('Coder')
    expect(stepAgentLabel(null)).toBe('')
    expect(stepAgentLabel({ settings: { agentName: null } })).toBe('已删除的 Agent')
    expect(stepAgentLabel({ settings: {} })).toBe('')
    expect(stepModelLabel({ nativeStep: { model: 'native', effort: 'low' } }, 'actual')).toBe('native · low')
    expect(stepModelLabel({ nativeStep: { model: 'native' } }, 'actual')).toBe('native')
    expect(stepModelLabel({}, 'internal:model')).toBe('internal:model')
    expect(stepModelLabel({}, null)).toBe('已删除的模型')
    expect(stepModelLabel({}, undefined)).toBe('')
    expect(stepModelLabel({ model: { modelName: 'old-shape' } }, undefined)).toBe('')
  })
  it('suppresses only consecutive unchanged labels in the same execution, retaining branch entries', () => {
    const context: EntryProjectionContext = { pendingTurnSummary: null, lastSettings: null }
    const messages: DialogueMessage[] = []
    let index = 0
    const project = (entryType: HarnessSessionEntryDTO['entryType'], payload: unknown) => projectDurableEntry({ entryId: String(++index), sessionId: 'session', parentEntryId: null, entryType, payload, createdAt: 1, usageCost: null }, messages, new Map(), context)
    for (const controlId of ['turn', 'turn', 'next']) {
      project('TURN_START', { ...start, controlId })
      project('MESSAGE', {
        message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'reply' }] },
        modelName: 'model-a',
      })
      project('TURN_END', {})
    }
    const footers = messages.filter(message => message.role === 'meta')
    expect(footers.map(message => message.stepLabel)).toEqual(['Coder · model-a', '', 'Coder · model-a'])
    expect(footers.every(message => message.endEntryId)).toBe(true)
  })
  it('shows each reply model in one thread', () => {
    const context: EntryProjectionContext = { pendingTurnSummary: null, lastSettings: null }
    const messages: DialogueMessage[] = []
    let index = 0
    const project = (entryType: HarnessSessionEntryDTO['entryType'], payload: unknown) => projectDurableEntry({ entryId: String(++index), sessionId: 'session', parentEntryId: null, entryType, payload, createdAt: 1, usageCost: null }, messages, new Map(), context)
    for (const [controlId, modelName] of [['turn-a', 'model-a'], ['turn-b', 'model-b']]) {
      project('TURN_START', { ...start, controlId })
      project('MESSAGE', {
        message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'reply' }] },
        modelName,
      })
      project('TURN_END', {})
    }
    const footers = messages.filter(message => message.role === 'meta')
    expect(footers.map(message => message.stepLabel)).toEqual(['Coder · model-a', 'Coder · model-b'])
  })
})
