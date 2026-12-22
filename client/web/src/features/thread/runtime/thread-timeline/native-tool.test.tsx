import { render } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import type { HarnessActiveAssistantOutputDTO, HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'
import { MessageList } from '../thread-panel/messages/MessageList'
import { buildThreadTimeline } from './thread-timeline-builder'
import { parseNativeToolDetails } from './native-tool'

const details = { kind: 'native.tool', action: { kind: 'read_file', target: '/repo/a', paths: ['a'], command: 'cat a', description: 'read' }, exitCode: 0, fileChanges: [{ path: 'a', status: 'modified' }], truncated: true, bytes: 100, images: [] }
const tool = { toolCallId: 'call', toolName: 'Read', rendererKey: 'native', argumentsJson: '{}', status: null, resultText: null, detailsJson: JSON.stringify(details) }
const output: HarnessActiveAssistantOutputDTO = { generationId: 'gen', turnStartEntryId: 'turn', requestHeadEntryId: 'head', status: 'RUNNING', attempt: 1, sequence: '0', contents: [{ type: 'tool', tool }], error: null, resultEntryId: null, createdAt: 1, updatedAt: 2 }
function entry(entryId: string, entryType: HarnessSessionEntryDTO['entryType'], payload: unknown): HarnessSessionEntryDTO {
  return { entryId, entryType, payload, sessionId: 'session', parentEntryId: null, createdAt: 1, usageCost: null }
}
const entries = [entry('turn', 'TURN_START', {}), entry('assistant', 'MESSAGE', { message: { role: 'ASSISTANT', contents: [{ type: 'tool_call', ...tool }] } }), entry('result', 'MESSAGE', { message: { role: 'TOOL', contents: [{ type: 'tool_result', ...tool, contents: [{ type: 'text', text: 'done' }] }] } })]

describe('native tool projection', () => {
  it('parses known fields without retaining invalid optional fields', () => {
    const expected = { action: details.action, exitCode: 0, fileChanges: details.fileChanges, truncated: true, bytes: 100, images: [] }
    expect(parseNativeToolDetails(details)).toEqual(expected)
  })
  it('discards invalid fields and normalizes unknown actions', () => {
    expect(parseNativeToolDetails({ kind: 'native.tool', action: { kind: 'custom', paths: [1], target: 1 }, bytes: -1, exitCode: '1', truncated: 'yes', images: false, fileChanges: [{}] }))
      .toEqual({ action: { kind: 'other' } })
    for (const value of [null, {}, { kind: 'native.tool' }, { kind: 'native.tool', action: { kind: 1 } }]) expect(parseNativeToolDetails(value)).toBeNull()
  })
  it('projects multiple tools and partial completion', () => {
    const timeline = buildThreadTimeline([], [], [], null, null, [], { ...output, contents: [
      { type: 'text', text: 'hello' }, ...output.contents,
      { type: 'tool', tool: { ...tool, toolCallId: 'second', status: 'FAILED', resultText: 'denied' } },
    ] })
    expect(timeline.messages.map((message) => message.status)).toEqual(['streaming', 'error', 'error'])
    expect(timeline.messages[2]).toMatchObject({ native: { action: details.action }, invocationStatus: 'FAILED', errorMessage: 'denied' })
  })
  it('pairs history and keeps the DOM card when durable history takes over', () => {
    const live = buildThreadTimeline([], [], [], null, null, [], output)
    const durable = buildThreadTimeline(entries, [], [], null, null, [], { ...output, resultEntryId: 'assistant' })
    expect(durable.messages.filter((message) => message.role === 'tool')).toHaveLength(2)
    const { container, rerender } = render(<MessageList messages={live.messages} />)
    const node = container.querySelector('.thread-turn-tool')
    expect(node).not.toBeNull()
    rerender(<MessageList messages={durable.messages} />)
    expect(container.querySelectorAll('.thread-turn-tool')).toHaveLength(1)
    expect(container.querySelector('.thread-turn-tool')).toBe(node)
  })
  it('retains live tools until the result entry is loaded and tolerates malformed details', () => {
    const result = buildThreadTimeline([], [], [], null, null, [], { ...output, resultEntryId: 'not-loaded', contents: [{ type: 'tool', tool: { ...tool, detailsJson: '{', status: 'UNKNOWN' } }] })
    expect(result.messages).toHaveLength(2)
    expect(result.messages[0]).toMatchObject({ toolName: 'Read', status: 'error', invocationStatus: 'UNKNOWN' })
    expect(result.messages[0]).not.toHaveProperty('native', expect.anything())
    expect(buildThreadTimeline([], [], []).messages).toEqual([])
  })
})
