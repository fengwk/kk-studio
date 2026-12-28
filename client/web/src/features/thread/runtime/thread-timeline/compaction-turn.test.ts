import { describe, expect, it } from 'vitest'
import {
  compactionCardTitleKey,
  compactionFailureReasonKey,
  latestRetainedAnchor,
  projectCompactionSeparator,
} from '@/features/thread/runtime/thread-timeline/compaction-turn'
import type { EntryType } from '@/shared/api/contracts/ai-runtime'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'

function entry(
  entryId: string,
  entryType: EntryType,
  payload: Record<string, unknown>,
): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: 'session-1',
    parentEntryId: null,
    entryType,
    payload,
    createdAt: 1767225600000,
    usageCost: null,
  }
}

function compactionStart(startEntryId: string, cutEntryId: string): HarnessSessionEntryDTO {
  return entry(startEntryId, 'COMPACTION_START', {
    compaction: {
      mode: 'SUMMARY',
      trigger: 'THRESHOLD',
      cutEntryId,
      childThreadId: `${startEntryId}-child`,
      joinInvocationId: `${startEntryId}-join`,
    },
  })
}

function compactionEnd(startEntryId: string, outcome: string, continueModel = false): HarnessSessionEntryDTO {
  return entry(`${startEntryId}-end`, 'COMPACTION_END', {
    compactionStartEntryId: startEntryId,
    outcome,
    continueModel,
    reason: null,
  })
}

describe('compaction card keys', () => {
  it('maps every lifecycle state to its own title key', () => {
    expect(compactionCardTitleKey('running')).toBe('ai.runtime.entry.compactionRunning')
    expect(compactionCardTitleKey('compacted')).toBe('ai.runtime.entry.compactionTitle')
    expect(compactionCardTitleKey('failed')).toBe('ai.runtime.entry.compactionFailed')
    expect(compactionCardTitleKey('stopped')).toBe('ai.runtime.entry.compactionStopped')
  })

  it('maps every durable error code to a short reason and falls back for unknown ones', () => {
    expect(compactionFailureReasonKey('COMPACTION_FAILED'))
      .toBe('ai.runtime.entry.compactionReason.failed')
    expect(compactionFailureReasonKey('COMPACTION_OUTPUT_TRUNCATED'))
      .toBe('ai.runtime.entry.compactionReason.truncated')
    expect(compactionFailureReasonKey('COMPACTION_CONTENT_FILTERED'))
      .toBe('ai.runtime.entry.compactionReason.filtered')
    expect(compactionFailureReasonKey('COMPACTION_INVALID_RESPONSE'))
      .toBe('ai.runtime.entry.compactionReason.invalidResponse')
    expect(compactionFailureReasonKey('COMPACTION_EMPTY_SUMMARY'))
      .toBe('ai.runtime.entry.compactionReason.emptySummary')
    expect(compactionFailureReasonKey('COMPACTION_BUDGET_EXCEEDED'))
      .toBe('ai.runtime.entry.compactionReason.budgetExceeded')
    expect(compactionFailureReasonKey('CONTEXT_LIMIT'))
      .toBe('ai.runtime.entry.compactionReason.contextLimit')
    expect(compactionFailureReasonKey('UNKNOWN_CODE'))
      .toBe('ai.runtime.entry.compactionReason.failed')
    expect(compactionFailureReasonKey(null))
      .toBe('ai.runtime.entry.compactionReason.failed')
  })
})

describe('latest retained anchor', () => {
  it('uses the last completed compaction and its first entry after the cut', () => {
    const entries = [
      entry('cut-1', 'TURN_END', {}),
      entry('retained-1', 'MESSAGE', {}),
      compactionStart('c1', 'cut-1'),
      entry('summary-1', 'COMPACTION', { summaryText: 'first' }),
      compactionEnd('c1', 'COMPLETED', true),
      entry('cut-2', 'TURN_END', {}),
      entry('retained-2', 'MESSAGE', {}),
      compactionStart('c2', 'cut-2'),
      entry('summary-2', 'COMPACTION', { summaryText: 'second' }),
      compactionEnd('c2', 'COMPLETED'),
    ]

    expect(latestRetainedAnchor(entries)).toEqual({
      cutEntryId: 'cut-2',
      beforeEntryId: 'retained-2',
    })
  })

  it('ignores failed, stopped and still-open compactions', () => {
    const base = [
      entry('cut', 'TURN_END', {}),
      entry('retained', 'MESSAGE', {}),
    ]
    expect(latestRetainedAnchor(base)).toBeNull()
    expect(latestRetainedAnchor([
      ...base,
      compactionStart('c1', 'cut'),
      entry('summary', 'COMPACTION', { summaryText: 'x' }),
      compactionEnd('c1', 'FAILED'),
    ])).toBeNull()
    expect(latestRetainedAnchor([
      ...base,
      compactionStart('c1', 'cut'),
      entry('summary', 'COMPACTION', { summaryText: 'x' }),
      compactionEnd('c1', 'STOPPED'),
    ])).toBeNull()
    expect(latestRetainedAnchor([...base, compactionStart('c1', 'cut')])).toBeNull()
  })

  it('never treats a legacy TURN_START compaction shape as a coordination span', () => {
    const legacy = entry('legacy', 'TURN_START', {
      reason: 'COMPACTION',
      compaction: { cutEntryId: 'cut' },
    })
    expect(latestRetainedAnchor([
      entry('cut', 'TURN_END', {}),
      entry('retained', 'MESSAGE', {}),
      legacy,
      entry('summary', 'COMPACTION', { summaryText: 'x' }),
      compactionEnd('legacy', 'COMPLETED'),
    ])).toBeNull()
  })

  it('does not recognize a completion without both summary and matching close', () => {
    const base = [
      entry('cut', 'TURN_END', {}),
      entry('retained', 'MESSAGE', {}),
      compactionStart('c1', 'cut'),
    ]
    expect(latestRetainedAnchor([...base, compactionEnd('c1', 'COMPLETED', true)])).toBeNull()
    expect(latestRetainedAnchor([
      ...base,
      entry('summary', 'COMPACTION', { summaryText: 'candidate' }),
      compactionEnd('other', 'COMPLETED', true),
    ])).toBeNull()
  })

  it('returns null when the cut entry is not on the loaded path', () => {
    expect(latestRetainedAnchor([
      compactionStart('c1', 'missing-cut'),
      entry('summary', 'COMPACTION', { summaryText: 'x' }),
      compactionEnd('c1', 'COMPLETED', true),
    ])).toBeNull()
  })
})

describe('compaction separator', () => {
  it('is a stable entry whose text states the summarized boundary', () => {
    const separator = projectCompactionSeparator('cut-1', 1767225600000)
    expect(separator).toMatchObject({
      id: 'compaction-separator:cut-1',
      role: 'entry',
      kind: 'compaction_separator',
      text: '以上内容已压缩为摘要',
      subjectEntryId: null,
      createdAt: 1767225600000,
    })
  })
})
