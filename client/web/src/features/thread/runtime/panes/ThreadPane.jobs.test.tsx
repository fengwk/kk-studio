import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render } from '@testing-library/react'
import { beforeEach, expect, it, vi } from 'vitest'
import type { ThreadPanelTranscriptInput } from '../thread-panel'
import type { ThreadProjection } from '../useThreadProjection'
import { ThreadPane } from './ThreadPane'

const state = vi.hoisted(() => ({ viewer: { id: 'actor' }, panel: vi.fn(), cancel: vi.fn() }))
vi.mock('@/features/account/account-context', async () => {
  const { createContext } = await import('react')
  return { AccountContext: createContext({ user: state.viewer }) }
})
vi.mock('@/shared/api/job-service', () => ({ cancelJob: state.cancel }))
vi.mock('@/features/thread/runtime/thread-panel', () => ({
  ThreadPanel: (props: unknown) => { state.panel(props); return null },
  ThreadStatusFooter: () => null,
}))
beforeEach(() => { vi.resetAllMocks(); state.viewer.id = 'actor' })
function mount() {
  const refetch = vi.fn().mockResolvedValue({})
  const projection = {
    threadId: 'thread', jobs: [{ jobId: 'job', stoppable: true }], unavailable: false,
    entries: [], toolInvocations: [], unconfirmedExecutions: [], queuedCustomMessages: [], queuedCommands: [],
    timeline: { messages: [], compactionInProgress: false }, snapshotQuery: { data: { currentActorId: 'actor', activeControlId: 'turn' }, refetch },
  } as unknown as ThreadProjection
  render(<QueryClientProvider client={new QueryClient()}><ThreadPane projection={projection} environment={null} activity={{}} views={{ initialConversationScrollTop: null }} /></QueryClientProvider>)
  const transcript = state.panel.mock.lastCall![0].transcript as ThreadPanelTranscriptInput
  return { runtime: transcript.jobRuntime!, refetch }
}
it('permits only the initiator to cancel and refreshes after success', async () => {
  state.cancel.mockResolvedValue(undefined)
  const { runtime, refetch } = mount()
  expect(runtime.jobs[0].stoppable).toBe(true)
  await runtime.onCancelJob!('job')
  expect(state.cancel).toHaveBeenCalledWith('thread', 'job', 'turn')
  expect(refetch).toHaveBeenCalledOnce()
})
it('hides cancellation for other members', () => {
  state.viewer.id = 'member'
  const { runtime } = mount()
  expect(runtime.jobs[0].stoppable).toBe(false)
  expect(runtime.onCancelJob).toBeUndefined()
})
it('propagates failures to the existing card error state without refreshing', async () => {
  state.cancel.mockRejectedValue(new Error('Denied'))
  const { runtime, refetch } = mount()
  await expect(runtime.onCancelJob!('job')).rejects.toThrow('Denied')
  expect(refetch).not.toHaveBeenCalled()
})
