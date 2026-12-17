import { describe, expect, it } from 'vitest'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline-builder'
import type { HarnessSessionEntryDTO, LocalHistorySummary } from '@/shared/api/generated/contracts'

const localHistory: LocalHistorySummary = {
  sharedContextInjected: false,
  nativeToolCallCount: 1,
  nativeTools: [{
    toolName: 'SHELL',
    inputSummary: 'RECORDED',
    outputSummary: 'EMPTY',
    status: 'COMPLETED',
    exitCode: 0,
    fileChangeCount: 2,
  }],
}

describe('Local history timeline projection', () => {
  it('preserves the dedicated wire summary from an assistant Entry without inspecting its payload', () => {
    const assistantEntry: HarnessSessionEntryDTO = {
      entryId: 'assistant-entry',
      sessionId: 'session',
      parentEntryId: null,
      entryType: 'MESSAGE',
      payload: { message: { role: 'ASSISTANT', contents: [] } },
      localHistory,
      createdAt: 1,
      usageCost: null,
    }

    const timeline = buildThreadTimeline([assistantEntry], [], [])

    expect(timeline.messages).toContainEqual(expect.objectContaining({
      id: 'assistant-entry',
      role: 'assistant',
      text: '',
      localHistory,
    }))
  })

  it('keeps the shared-context marker from a user Entry even when the message has no text', () => {
    const contextSummary: LocalHistorySummary = {
      sharedContextInjected: true,
      nativeToolCallCount: 0,
      nativeTools: [],
    }
    const userEntry: HarnessSessionEntryDTO = {
      entryId: 'user-entry',
      sessionId: 'session',
      parentEntryId: null,
      entryType: 'MESSAGE',
      payload: { message: { role: 'USER', contents: [] } },
      localHistory: contextSummary,
      createdAt: 1,
      usageCost: null,
    }

    const timeline = buildThreadTimeline([userEntry], [], [])

    expect(timeline.messages).toContainEqual(expect.objectContaining({
      id: 'user-entry',
      role: 'user',
      localHistory: contextSummary,
    }))
  })
})
