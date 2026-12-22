import { describe, expect, it } from 'vitest'
import { stepAgentLabel, stepModelLabel } from './step-footer'
import { projectDurableEntry } from './entry-projection'
import type { EntryProjectionContext } from './entry-projection-context'
import type { DialogueMessage } from './thread-timeline-types'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'

const start = { identity: { turnId: 'turn' }, settings: { agentName: 'Coder', execution: { driver: 'builtin', settings: { modelName: 'selected', variant: 'high' } } } }
describe('step labels', () => {
  it('uses the frozen native, cloud actual, executed fallback, or selected model in order', () => {
    expect(stepAgentLabel(start)).toBe('Coder')
    expect(stepAgentLabel(null)).toBe('')
    expect(stepModelLabel(start, { nativeStep: { model: 'native', effort: 'low' }, model: { modelName: 'actual' } })).toBe('native · low')
    expect(stepModelLabel(start, { model: { modelName: 'internal:model', variant: 'high' } })).toBe('selected · high')
    expect(stepModelLabel({ ...start, executedSelection: { driver: 'builtin', settings: { modelName: 'fallback' } } }, null)).toBe('fallback')
    expect(stepModelLabel(start, null)).toBe('selected · high')
    expect(stepModelLabel({ settings: { execution: { settings: { model: 'local', effort: 'low' } } } }, {})).toBe('local · low')
    expect(stepModelLabel({}, {})).toBe('')
    expect(stepModelLabel(start, { nativeStep: { model: 'native' } })).toBe('native')
    const groupStart = { ...start, settings: { ...start.settings, execution: { driver: 'builtin', settings: { modelName: 'Model group', variant: 'default' } } }, identity: { agent: { effectiveParameters: JSON.stringify({ model: { kind: 'GROUP', members: [{ ownerId: 'owner', modelId: 'member-id', name: 'Member Public' }] } }) } } }
    expect(stepModelLabel(groupStart, { model: { modelName: 'owner:member-id', variant: 'high' } })).toBe('Member Public · high')
  })
  it('suppresses only consecutive unchanged labels in the same execution, retaining branch entries', () => {
    const context: EntryProjectionContext = { pendingTurnSummary: null, lastSettings: null }
    const messages: DialogueMessage[] = []
    let index = 0
    const project = (entryType: HarnessSessionEntryDTO['entryType'], payload: unknown) => projectDurableEntry({ entryId: String(++index), sessionId: 'session', parentEntryId: null, entryType, payload, createdAt: 1, usageCost: null }, messages, new Map(), context)
    for (const turnId of ['turn', 'turn', 'next']) {
      project('TURN_START', { ...start, identity: { turnId } })
      project('TURN_END', {})
    }
    const footers = messages.filter(message => message.role === 'meta')
    expect(footers.map(message => message.stepLabel)).toEqual(['Coder · selected · high', '', 'Coder · selected · high'])
    expect(footers.every(message => message.endEntryId)).toBe(true)
  })
})
