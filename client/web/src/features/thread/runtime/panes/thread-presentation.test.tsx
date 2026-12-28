import { act, fireEvent, render, renderHook, screen, waitFor } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import { copyTextToClipboard } from '@/shared/lib/clipboard'
import { threadIdentity, useThreadPresentation } from './thread-presentation'
import { ThreadPresentationActions } from './ThreadPresentationActions'
import type { HarnessThreadDTO } from '@/shared/api/generated/contracts'

vi.mock('@/shared/lib/clipboard', () => ({ copyTextToClipboard: vi.fn() }))

const thread: HarnessThreadDTO = {
  threadId: 'child', name: 'worker', sessionId: 'session', headEntryId: 'head',
  parentThreadId: 'parent', rootThreadId: 'root', yoloEnabled: false,
  version: '1', status: 'IDLE',
  executionControl: 'RUNNABLE', contextWindow: 128_000, createdAt: 0, updatedAt: 0,
  branchSettings: {
    agentId: 'agent-researcher',
    agentName: 'researcher',
    driver: 'builtin',
    execution: createBuiltinExecution('11111111-1111-4111-8111-111111111111', 'deep', 'model'),
    modelName: 'model',
    variant: 'deep',
  },
}

function options(onParent = vi.fn(), active = true) {
  return {
    projection: { thread },
    threadId: 'child', active, onParent,
  }
}

describe('child thread presentation', () => {
  it('uses the actual branch model variant as identity, independent of a loaded catalog', () => {
    expect(threadIdentity({ thread })).toBe('researcher · model (deep)')
    expect(threadIdentity({ thread: { ...thread, branchSettings: { ...thread.branchSettings, agentEnvironmentName: 'archlinux' } } })).toBe('researcher · archlinux · model (deep)')
    expect(threadIdentity({ thread: undefined })).toBeNull()
    expect(Reflect.apply(threadIdentity, undefined, [{ thread: null }])).toBeNull()
    expect(threadIdentity({
      thread: {
        ...thread,
        branchSettings: {
          ...thread.branchSettings,
          variant: '  ',
        },
      },
    })).toBe('researcher · model')
  })

  it('formats deleted Agent and model labels', () => {
    expect(threadIdentity({
      thread: {
        ...thread,
        branchSettings: {
          ...thread.branchSettings,
          agentName: null,
          driver: null,
          execution: null,
          modelName: null,
          variant: null,
        },
      },
    })).toBe('已删除的 Agent')
  })

  it('formats a deleted model when the Agent still exists', () => {
    expect(threadIdentity({
      thread: {
        ...thread,
        branchSettings: {
          ...thread.branchSettings,
          execution: createBuiltinExecution('11111111-1111-4111-8111-111111111111', 'deep', null),
          modelName: null,
          variant: null,
        },
      },
    })).toBe('researcher · 已删除的模型')
  })

  it('only invokes the latest parent callback for the current active thread view', () => {
    const initialCallback = vi.fn()
    const { result, rerender } = renderHook(useThreadPresentation, {
      initialProps: options(initialCallback),
    })
    const action = result.current.act
    act(() => action('stale', 'parent'))
    act(() => action('child', 'parent'))
    expect(initialCallback).toHaveBeenCalledExactlyOnceWith('parent')

    const inactiveCallback = vi.fn()
    rerender({ ...options(inactiveCallback, false) })
    act(() => action('child', 'parent'))
    expect(inactiveCallback).not.toHaveBeenCalled()

    const changedCallback = vi.fn()
    rerender({ ...options(changedCallback), threadId: 'other' })
    act(() => action('child', 'parent'))
    expect(changedCallback).not.toHaveBeenCalled()
    expect(result.current.act).toBe(action)
  })

  it('uses a button for parent navigation and preserves child identity and copy behavior', async () => {
    setLocale('zh-CN')
    const threadId = '0f3c9a2e-1111-4000-8000-000000000001'
    const onParent = vi.fn()
    const initial = {
      ...options(onParent),
      threadId,
      projection: { thread: { ...thread, threadId } },
    }
    const { result } = renderHook(useThreadPresentation, { initialProps: initial })
    render(<ThreadPresentationActions view={result.current} />)

    expect(screen.getByText('0f3c9a2e')).toHaveAttribute('title', threadId)
    expect(document.body.textContent).not.toContain('1111-4000')
    expect(screen.queryByRole('link')).toBeNull()
    expect(screen.getByRole('button', { name: '回到父 Agent' })).toBeInTheDocument()
    expect(screen.getByText('researcher · model (deep)')).toHaveAttribute('title', 'researcher · model (deep)')

    fireEvent.click(screen.getByRole('button', { name: '回到父 Agent' }))
    expect(onParent).toHaveBeenCalledExactlyOnceWith('parent')

    vi.mocked(copyTextToClipboard).mockResolvedValue(true)
    fireEvent.click(screen.getByRole('button', { name: '复制 Thread ID' }))
    await waitFor(() => expect(copyTextToClipboard).toHaveBeenCalledWith(
      threadId, { shouldFallback: expect.any(Function) },
    ))
  })

  it('shows a child Thread named main and keeps navigation on its execution parent', () => {
    const onParent = vi.fn()
    const namedMain = { ...thread, name: 'main' }
    const { result } = renderHook(useThreadPresentation, {
      initialProps: { ...options(onParent), projection: { thread: namedMain } },
    })
    expect(result.current.name).toBe('main')
    act(() => result.current.act('child', 'parent'))
    expect(onParent).toHaveBeenCalledExactlyOnceWith('parent')
  })

  it('does not offer child identity or parent navigation for a root thread', () => {
    const rootThread = { ...thread, parentThreadId: null }
    const { result } = renderHook(useThreadPresentation, { initialProps: {
      ...options(), projection: { thread: rootThread },
    } })
    render(<ThreadPresentationActions view={result.current} />)
    expect(document.querySelector('.chat-space-view-short-id')).toBeNull()
    expect(screen.queryByRole('button', { name: '复制 Thread ID' })).toBeNull()
    expect(screen.queryByRole('button', { name: '回到父 Agent' })).toBeNull()
  })
})
