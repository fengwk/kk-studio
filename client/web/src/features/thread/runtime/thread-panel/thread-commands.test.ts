import { describe, expect, it } from 'vitest'
import {
  buildThreadCommands,
  dedupeThreadCommands,
  filterThreadCommands,
  THREAD_COMMANDS,
} from '@/features/thread/runtime/thread-panel/thread-commands'

describe('thread command registry', () => {
  it('contains only commands supported by the thread composer', () => {
    expect(THREAD_COMMANDS.map(({ id }) => id)).toEqual([
      'models', 'stop', 'upload', 'debug', 'agent',
    ])
  })

  it('filters command names and keywords and strips a slash prefix', () => {
    expect(filterThreadCommands('/age').map(({ id }) => id)).toEqual(['agent'])
    expect(filterThreadCommands('/sto').map(({ id }) => id)).toEqual(['stop'])
    expect(filterThreadCommands('interrupt').map(({ id }) => id)).toEqual(['stop'])
    expect(filterThreadCommands('debug').map(({ id }) => id)).toEqual(['debug'])
    expect(filterThreadCommands('no such command')).toEqual([])
    expect(filterThreadCommands(' ')).toEqual(THREAD_COMMANDS)
  })

  it('includes compact only for root threads and deduplicates commands by id', () => {
    const rootWithCompactAndTree = buildThreadCommands({
      includeCompact: true,
      compactionState: { status: 'ready', availability: { available: true, disabledReason: null } },
      includeTree: true,
    })
    expect(rootWithCompactAndTree.map(({ id }) => id)).toEqual([
      'models', 'stop', 'upload', 'debug', 'agent', 'compact', 'tree',
    ])
    const compactCmd = rootWithCompactAndTree.find(({ id }) => id === 'compact')
    expect(compactCmd?.disabled).toBeFalsy()

    const draftLike = buildThreadCommands({ includeCompact: false, includeTree: false })
    expect(draftLike.some(({ id }) => id === 'compact' || id === 'tree')).toBe(false)

    const deduped = dedupeThreadCommands([
      ...rootWithCompactAndTree,
      ...rootWithCompactAndTree,
    ])
    expect(deduped.map(({ id }) => id)).toEqual([
      'models', 'stop', 'upload', 'debug', 'agent', 'compact', 'tree',
    ])
  })

  it('maps compaction availability and pending states to disabled reasons', () => {
    const busy = buildThreadCommands({
      includeCompact: true,
      compactionState: {
        status: 'ready',
        availability: { available: false, disabledReason: 'THREAD_BUSY' },
      },
    }).find(({ id }) => id === 'compact')
    expect(busy?.disabled).toBe(true)
    expect(busy?.disabledReasonKey).toBe('ai.runtime.command.disabled.compaction.threadBusy')

    const pending = buildThreadCommands({
      includeCompact: true,
      compactionState: { status: 'ready', availability: { available: true, disabledReason: null } },
      compactPending: true,
    }).find(({ id }) => id === 'compact')
    expect(pending?.disabled).toBe(true)
    expect(pending?.disabledReasonKey).toBe('ai.runtime.command.disabled.compaction.pending')
  })
})
