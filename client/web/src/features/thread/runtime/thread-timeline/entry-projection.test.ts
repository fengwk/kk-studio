import { describe, expect, it } from 'vitest'
import {
  projectDurableEntry,
  type EntryProjectionContext,
} from '@/features/thread/runtime/thread-timeline/entry-projection'
import type { DialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { getLocale, LOCALE_STORAGE_KEY, setLocale } from '@/shared/i18n'
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import {
  ENTRY_TYPE_VALUES,
  type HarnessBranchSettingsDTO,
  type HarnessSessionEntryDTO,
} from '@/shared/api/generated/contracts'

function projectionContext(): EntryProjectionContext {
  return { pendingTurnSummary: null, lastSettings: null }
}

function abortedEntry(
  text: string,
  thinking: string,
  entryId = 'aborted-1',
): HarnessSessionEntryDTO {
  const message = {
    role: 'ASSISTANT',
    contents: [] as Array<Record<string, unknown>>,
  }
  if (text) {
    message.contents.push({ type: 'text', text })
  }
  if (thinking) {
    message.contents.push({ type: 'thinking', text: thinking })
  }
  return {
    entryId,
    sessionId: 'session-1',
    parentEntryId: '2',
    entryType: 'ASSISTANT_ABORTED',
    payload: { message },
    createdAt: 1782864000000,
    usageCost: null,
  }
}

describe('ASSISTANT_ABORTED entry projection', () => {
  it('renders aborted assistant text with aborted=true and clears realtime overlay flags', () => {
    const messages: DialogueMessage[] = []
    projectDurableEntry(abortedEntry('partial answer', 'thinking'), messages, new Map(), projectionContext())
    expect(messages).toHaveLength(1)
    const msg = messages[0]
    expect(msg).toMatchObject({
      id: 'aborted-1',
      role: 'assistant',
      text: 'partial answer',
      status: 'done',
      aborted: true,
    })
    if (msg.role !== 'assistant') {
      throw new Error('Expected assistant message')
    }
    expect(msg.thinking).toBe('thinking')
  })

  it('renders aborted assistant thinking-only content', () => {
    const messages: DialogueMessage[] = []
    projectDurableEntry(abortedEntry('', 'reasoning'), messages, new Map(), projectionContext())
    expect(messages).toHaveLength(1)
    const msg = messages[0]
    expect(msg).toMatchObject({ text: '', aborted: true })
    if (msg.role !== 'assistant') {
      throw new Error('Expected assistant message')
    }
    expect(msg.thinking).toBe('reasoning')
  })
})

const settings: HarnessBranchSettingsDTO = {
  agentName: 'coder',
  execution: createBuiltinExecution('gone', 'default'),
}

function turnStart(executedSelection: unknown): HarnessSessionEntryDTO {
  return {
    entryId: 'turn-1',
    sessionId: 'session-1',
    parentEntryId: 'root-1',
    entryType: 'TURN_START',
    payload: { reason: 'INPUT', settings, executedSelection },
    createdAt: 1792368000000,
    usageCost: null,
  }
}

function project(entry: HarnessSessionEntryDTO): DialogueMessage[] {
  const messages: DialogueMessage[] = []
  projectDurableEntry(entry, messages, new Map(), {
    pendingTurnSummary: null,
    lastSettings: settings,
  })
  return messages
}

describe('TURN_START executedSelection fallback projection', () => {
  // 模型失效改用 Agent 默认模型时，时间线说明本轮实际使用的模型，且不当作设置变更。
  it('announces the default model that served the turn', () => {
    const previousLocale = getLocale()
    const storedLocale = localStorage.getItem(LOCALE_STORAGE_KEY)
    try {
      setLocale('en-US')
      const messages = project(
        turnStart(createBuiltinExecution('gpt-5', 'default')),
      )
      expect(messages).toHaveLength(1)
      expect(messages[0]).toMatchObject({ id: 'entry:turn-1:model-fallback', kind: 'settings_change' })
      expect(JSON.stringify(messages[0])).toContain('this turn used the agent default model')
    } finally {
      setLocale(previousLocale)
      if (storedLocale === null) {
        localStorage.removeItem(LOCALE_STORAGE_KEY)
      } else {
        localStorage.setItem(LOCALE_STORAGE_KEY, storedLocale)
      }
    }
  })

  it('stays silent when the turn ran on the thread model', () => {
    expect(project(turnStart(null))).toEqual([])
    expect(project(turnStart({ driver: 'builtin', settings: {} }))).toEqual([])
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
    if (entryType === 'NATIVE_COMPACTION') {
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
