import { describe, expect, it } from 'vitest'
import {
  projectDurableEntry,
  type EntryProjectionContext,
} from '@/features/thread/runtime/thread-timeline/entry-projection'
import type { DialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import {
  ENTRY_TYPE_VALUES,
  type HarnessSessionEntryDTO,
} from '@/shared/api/generated/contracts'
import { parseSettingsSnapshot } from '@/features/thread/runtime/thread-timeline/entry-event-projection'
import type { SettingsSnapshot } from '@/features/thread/runtime/thread-timeline/entry-event-projection'

function projectionContext(): EntryProjectionContext {
  return { pendingTurnSummary: null, lastSettings: null }
}

function abortedEntry(text: string): HarnessSessionEntryDTO {
  return {
    entryId: 'aborted-1',
    sessionId: 'session-1',
    parentEntryId: '2',
    entryType: 'ASSISTANT_ABORTED',
    payload: { message: { role: 'ASSISTANT', contents: [{ type: 'text', text }] } },
    createdAt: 1782864000000,
    usageCost: null,
  }
}

describe('ASSISTANT_ABORTED entry projection', () => {
  it('renders aborted assistant text with aborted=true and clears realtime overlay flags', () => {
    const messages: DialogueMessage[] = []
    projectDurableEntry(abortedEntry('partial answer'), messages, new Map(), projectionContext())
    expect(messages).toHaveLength(1)
    const msg = messages[0]
    expect(msg).toMatchObject({
      id: 'aborted-1',
      role: 'assistant',
      text: 'partial answer',
      status: 'done',
      aborted: true,
    })
  })
})

const MODEL_A = '11111111-1111-4111-8111-111111111111'
const MODEL_B = '22222222-2222-4222-8222-222222222222'

const settings = {
  agentId: 'agent-1',
  agentName: 'coder',
  execution: createBuiltinExecution(MODEL_A, 'default', 'gone'),
}

function snapshotOf(overrides: Record<string, unknown> = {}): SettingsSnapshot {
  return parseSettingsSnapshot({ ...settings, ...overrides })!
}

function turnStart(overrides: Record<string, unknown> = {}): HarnessSessionEntryDTO {
  return {
    entryId: 'turn-1',
    sessionId: 'session-1',
    parentEntryId: 'root-1',
    entryType: 'TURN_START',
    payload: { reason: 'INPUT', settings, ...overrides },
    createdAt: 1792368000000,
    usageCost: null,
  }
}

function project(
  entry: HarnessSessionEntryDTO,
  before: SettingsSnapshot | null = snapshotOf(),
): DialogueMessage[] {
  const messages: DialogueMessage[] = []
  projectDurableEntry(entry, messages, new Map(), {
    pendingTurnSummary: null,
    lastSettings: before,
  })
  return messages
}

describe('TURN_START settings projection', () => {
  it('announces Agent changes by agentId, not by name', () => {
    const renamed = { ...settings, agentName: 'renamed' }
    expect(project(turnStart({ settings: renamed }))).toEqual([])

    const messages = project(turnStart({
      settings: { ...settings, agentId: 'agent-2', agentName: 'other' },
    }))
    expect(messages).toHaveLength(1)
    expect(messages[0]).toMatchObject({ id: 'entry:turn-1:agent', kind: 'settings_change' })
    expect(JSON.stringify(messages[0])).toContain('other')
  })

  it('announces model changes and names the Agent default when the override is removed', () => {
    const chosen = project(turnStart({
      settings: {
        ...settings,
        execution: createBuiltinExecution(MODEL_B, 'high', 'vendor:model:free'),
      },
    }))
    expect(chosen).toHaveLength(1)
    expect(chosen[0]).toMatchObject({ id: 'entry:turn-1:model', kind: 'settings_change' })
    expect(JSON.stringify(chosen[0])).toContain('vendor:model:free (high)')

    const removed = project(turnStart({
      settings: { ...settings, execution: null },
    }))
    expect(removed).toHaveLength(1)
    expect(JSON.stringify(removed[0])).toContain('Agent 默认值')
  })

  it('does not announce a model change when only the model name changed', () => {
    const renamed = {
      ...settings,
      execution: createBuiltinExecution(MODEL_A, 'default', 'renamed-model'),
    }
    expect(project(turnStart({ settings: renamed }))).toEqual([])
  })

  it('shows one Agent entry when Agent and override change together without a new override', () => {
    const withOverride = {
      ...settings,
      execution: createBuiltinExecution(MODEL_A, 'default', 'gone'),
    }
    const messages = project(
      turnStart({ settings: { agentId: 'agent-2', agentName: 'other', execution: null } }),
      snapshotOf({ execution: createBuiltinExecution(MODEL_A, 'default', 'gone') }),
    )
    expect(messages.map((message) => message.id)).toEqual(['entry:turn-1:agent'])
    expect(withOverride.execution).not.toBeNull()
  })

  it('shows Agent and model entries when the new turn has its own override', () => {
    const messages = project(
      turnStart({
        settings: {
          agentId: 'agent-2',
          agentName: 'other',
          execution: createBuiltinExecution(MODEL_B, 'high', 'chosen'),
        },
      }),
      snapshotOf({ execution: createBuiltinExecution(MODEL_A, 'default', 'gone') }),
    )
    expect(messages.map((message) => message.id)).toEqual(['entry:turn-1:agent', 'entry:turn-1:model'])
  })

  it('formats deleted Agent and deleted model names', () => {
    const deletedAgent = project(turnStart({
      settings: { ...settings, agentId: 'agent-2', agentName: null },
    }))
    expect(JSON.stringify(deletedAgent[0])).toContain('已删除的 Agent')

    const deletedModel = project(turnStart({
      settings: {
        ...settings,
        execution: createBuiltinExecution(MODEL_B, null, null),
      },
    }))
    expect(JSON.stringify(deletedModel[0])).toContain('已删除的模型')
  })

  it('projects root settings with the model in effect', () => {
    const messages = project({
      ...turnStart(),
      entryId: 'root-1',
      entryType: 'ROOT',
      payload: { settings: { ...settings, execution: null } },
    }, null)
    expect(messages).toHaveLength(1)
    expect(messages[0]).toMatchObject({ id: 'entry:root-1', kind: 'root' })
    expect(JSON.stringify(messages[0])).toContain('coder')
    expect(JSON.stringify(messages[0])).toContain('Agent 默认值')
  })

  it('rejects incomplete settings snapshots instead of diffing them', () => {
    const messages = project(turnStart({
      settings: { agentName: 'coder', execution: createBuiltinExecution(MODEL_A, 'default', 'gone') },
    }))
    expect(messages).toHaveLength(1)
    expect(messages[0]).toMatchObject({ id: 'entry:turn-1', kind: 'invalid_settings' })
    expect(JSON.stringify(messages[0])).toContain('配置快照不可解析')
  })
})

describe('authoritative EntryType coverage', () => {
  it.each(ENTRY_TYPE_VALUES)('%s has an explicit dialogue projection', (entryType) => {
    const payload: Record<string, unknown> = {
      message: { role: 'USER', contents: [{ type: 'text', text: 'input' }] },
    }
    if (entryType === 'MODEL_ATTEMPT_FAILURE') {
      Object.assign(payload, {
        attempt: { attempt: 1, sequence: 0, text: '', thinking: '' },
        error: { code: 'TRANSIENT', message: 'failed' },
        retryAt: '2026-01-01T00:00:05Z',
      })
    }
    const messages: DialogueMessage[] = []
    projectDurableEntry({
      entryId: `entry-${entryType}`,
      sessionId: 'session-1',
      parentEntryId: null,
      entryType,
      payload,
      createdAt: 1782864000000,
      usageCost: null,
    }, messages, new Map(), projectionContext())

    expect(messages.some((message) => message.role === 'entry' && message.kind === 'unknown_entry')).toBe(false)
    if (entryType === 'NATIVE_COMPACTION' || entryType === 'STOP'
      || entryType === 'COMPACTION' || entryType === 'COMPACTION_START' || entryType === 'COMPACTION_END') {
      expect(messages).toEqual([])
    }
  })
})

it('projects baseline and delta context without inserting platform content into user text', () => {
  const messages: DialogueMessage[] = []
  const context = projectionContext()
  const project = (entryType: HarnessSessionEntryDTO['entryType'], payload: unknown, entryId: string) => projectDurableEntry({ entryId, sessionId: 'session', parentEntryId: null, entryType, payload, createdAt: 1, usageCost: null }, messages, new Map(), context)
  project('SYSTEM', { baseline: true, sections: [{ name: 'role', bytes: 100 }, { name: 'custom', bytes: 0 }, { name: 'bad' }] }, 'baseline')
  project('SYSTEM', { baseline: false, sections: [], removedSections: ['role', 1], addedTools: ['read', 'write'], removedTools: ['shell'] }, 'delta')
  project('MESSAGE', { message: { role: 'USER', contents: [{ type: 'text', text: 'original user text' }] } }, 'user')
  expect(messages[0]).toMatchObject({ kind: 'system', systemContext: { baseline: true, sections: [{ name: 'role', bytes: 100 }, { name: 'custom', bytes: 0 }] } })
  expect(messages[1]).toMatchObject({ kind: 'system', systemContext: { baseline: false, removedSections: ['role'], addedTools: 2, removedTools: 1 } })
  expect(messages[2]).toMatchObject({ role: 'user', text: 'original user text' })
})

describe('native launch projection', () => {
  function native(
    entryId: string, entryType: 'NATIVE_LAUNCH' | 'NATIVE_TERMINAL', payload: Record<string, unknown>,
  ): HarnessSessionEntryDTO {
    return { entryId, sessionId: 'session-1', parentEntryId: '1', entryType, payload, createdAt: 1, usageCost: null }
  }
  const user = (text: string) => ({ role: 'USER', contents: [{ type: 'text', text }] })
  const launch = native('launch-1', 'NATIVE_LAUNCH', { settings, ownerThreadId: 'thread-1', input: [user('hello')] })
  const project = (...entries: HarnessSessionEntryDTO[]) => {
    const messages: DialogueMessage[] = []
    const context = projectionContext()
    const tools = new Map<string, string[]>()
    entries.forEach(entry => projectDurableEntry(entry, messages, tools, context))
    return messages
  }

  it('shows the input while no model turn has started', () => {
    expect(project(launch)).toMatchObject([{ role: 'user', text: 'hello', subjectEntryId: 'launch-1' }])
  })

  it('shows the user message exactly once after the turn records it', () => {
    const recorded: HarnessSessionEntryDTO = {
      ...launch, entryId: 'message-1', entryType: 'MESSAGE', payload: { message: user('hello') },
    }
    expect(project(launch, turnStart(), recorded).filter(message => message.role === 'user'))
      .toMatchObject([{ id: 'message-1', text: 'hello' }])
  })

  it('keeps launch and unanswered input when the launch fails', () => {
    const terminal = native('terminal-1', 'NATIVE_TERMINAL', {
      status: 'FAILED', error: { code: 'LAUNCH_FAILED' }, unansweredInput: [user('and this')],
    })
    expect(project(launch, terminal, turnStart())).toMatchObject([
      { role: 'user', text: 'hello' },
      { role: 'user', text: 'and this' },
      { role: 'model_attempt_failure', errorCode: 'LAUNCH_FAILED' },
    ])
  })

  it('shows a cancelled launch as stopped rather than failed', () => {
    const terminal = native('terminal-1', 'NATIVE_TERMINAL', { status: 'CANCELLED', error: null, unansweredInput: [] })
    expect(project(launch, terminal).at(-1)).toMatchObject({ role: 'entry', kind: 'process_notice' })
  })
})
