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
    threadId: '101', jobs: [{ source: 'KK', jobId: '301', stoppable: true }, { source: 'NATIVE', jobId: '301', stoppable: true }], unavailable: false,
    entries: [], toolInvocations: [], unconfirmedExecutions: [], queuedCustomMessages: [], queuedCommands: [],
    timeline: { messages: [], compactionInProgress: false }, snapshotQuery: { data: { currentActorId: 'actor', activeControlId: '201' as string | null }, refetch },
  }
  const client = new QueryClient()
  const pane = () => <QueryClientProvider client={client}><ThreadPane projection={projection as unknown as ThreadProjection} environment={null} activity={{}} views={{ initialConversationScrollTop: null }} /></QueryClientProvider>
  const view = render(pane())
  const runtime = () => (state.panel.mock.lastCall![0].transcript as ThreadPanelTranscriptInput).jobRuntime!
  return { runtime, refetch, projection, update: () => view.rerender(pane()) }
}
it('permits only the initiator to cancel and refreshes after success', async () => {
  state.cancel.mockResolvedValue(undefined)
  const { runtime, refetch } = mount()
  expect(runtime().jobs.every(job => job.stoppable)).toBe(true)
  await runtime().onCancelJob!({ source: 'KK', jobId: '301' })
  await runtime().onCancelJob!({ source: 'NATIVE', jobId: '301' })
  expect(state.cancel.mock.calls).toEqual([
    ['101', { source: 'KK', jobId: '301' }, '201'],
    ['101', { source: 'NATIVE', jobId: '301' }, '201'],
  ])
  expect(refetch).toHaveBeenCalledTimes(2)
})
it('hides cancellation for other members', () => {
  state.viewer.id = 'member'
  const { runtime } = mount()
  expect(runtime().jobs.every(job => !job.stoppable)).toBe(true)
  expect(runtime().onCancelJob).toBeUndefined()
})
it.each(['actor', 'control', 'access'])('disables both sources when the pane loses %s', lost => {
  const { runtime, projection, update } = mount()
  expect(runtime().onCancelJob).toBeTypeOf('function')
  if (lost === 'actor') projection.snapshotQuery.data.currentActorId = 'another-actor'
  if (lost === 'control') projection.snapshotQuery.data.activeControlId = null
  if (lost === 'access') projection.unavailable = true
  update()
  expect(runtime().onCancelJob).toBeUndefined()
  expect(state.cancel).not.toHaveBeenCalled()
})
it('propagates failures to the existing card error state without refreshing', async () => {
  state.cancel.mockRejectedValue(new Error('Denied'))
  const { runtime, refetch } = mount()
  await expect(runtime().onCancelJob!({ source: 'NATIVE', jobId: '301' })).rejects.toThrow('Denied')
  expect(refetch).not.toHaveBeenCalled()
})
