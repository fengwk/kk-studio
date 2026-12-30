import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { beforeEach, expect, it, vi } from 'vitest'
import { ApiError } from '@/shared/api/client'
import { getSystemSection } from '@/shared/api/system-context-service'
import { buildThreadTimeline } from './thread-timeline/thread-timeline-builder'
import { SystemContextProvider } from './system-context-provider'
import { ThreadEventDetail } from './thread-panel/ThreadEventDetail'
import { SystemContextBlock } from './thread-panel/messages/SystemContextBlock'
import type { EntryAuditMessage } from './thread-timeline/thread-timeline-types'
vi.mock('@/shared/api/system-context-service', () => ({ getSystemSection: vi.fn() }))
const read = vi.mocked(getSystemSection)
const message = (sessionId = 'session'): EntryAuditMessage => ({ id: 'system', role: 'entry', kind: 'system', title: '', text: '', createdAt: 1, subjectEntryId: 'entry', systemContext: { sessionId, baseline: true, sections: [{ name: 'platform', bytes: 10 }, { name: 'custom', bytes: 0 }, { name: 'skills', bytes: 5 }, { name: 'role', bytes: 3 }], removedSections: ['host-rules'], addedTools: 2, removedTools: 1 } })
function toggle(details: HTMLDetailsElement, open: boolean) {
  act(() => { details.open = open; fireEvent(details, new Event('toggle')) })
}
function setup() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const view = (session = 'session') => <QueryClientProvider client={client}><SystemContextProvider><SystemContextBlock key={session} message={message(session)} /></SystemContextProvider></QueryClientProvider>
  const rendered = render(view())
  const outer = () => document.querySelector('details')!
  const section = () => document.querySelectorAll('details')[1] as HTMLDetailsElement
  return { ...rendered, view, outer, section }
}
beforeEach(() => read.mockReset())
it('reads the same section from the correct projected baseline and delta entries', async () => {
  const { messages } = buildThreadTimeline(['11', '12'].map((entryId, index) => ({
    entryId, sessionId: '31', parentEntryId: index ? '11' : null, entryType: 'SYSTEM', createdAt: index + 1, usageCost: null,
    payload: { baseline: index === 0, sections: [{ name: 'role', bytes: 10 }] },
  })), [], [])
  read.mockImplementation(async (_, entryId) => ({ text: `body ${entryId}` }))
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const { container } = render(<QueryClientProvider client={client}><SystemContextProvider>
    {messages.map(item => item.role === 'entry' && item.kind === 'system' && (
      <SystemContextBlock key={item.id} message={item} />
    ))}
  </SystemContextProvider></QueryClientProvider>)
  const rows = container.querySelectorAll<HTMLDetailsElement>('details:not(details details)')
  expect(rows).toHaveLength(2)
  for (const [index, row] of Array.from(rows).entries()) {
    toggle(row, true)
    toggle(row.querySelector('details')!, true)
    await screen.findByText(`body ${11 + index}`)
  }
  expect(read.mock.calls.map(call => call.slice(0, 3))).toEqual([['31', '11', 'role'], ['31', '12', 'role']])
})

it('shows a compact baseline/delta row and lazily loads plain text, retaining cache by session', async () => {
  read.mockResolvedValue({ text: '<script>not HTML</script>' })
  const ui = setup()
  expect(screen.getByText(/上下文 · 首次/)).toHaveTextContent('+1')
  expect(screen.getByText(/工具/)).toHaveTextContent('+2 −1')
  expect(read).not.toHaveBeenCalled()
  toggle(ui.outer(), true)
  expect(read).not.toHaveBeenCalled()
  toggle(ui.section(), true)
  await screen.findByText('<script>not HTML</script>')
  expect(document.querySelector('script')).toBeNull()
  toggle(ui.section(), false)
  toggle(ui.section(), true)
  expect(read).toHaveBeenCalledTimes(1)
  ui.rerender(ui.view('another-session'))
  toggle(ui.outer(), true); toggle(ui.section(), true)
  await waitFor(() => expect(read).toHaveBeenCalledTimes(2))
  expect(read.mock.calls[1].slice(0, 3)).toEqual(['another-session', 'entry', 'platform'])
})
it('shows loading, denies 403 without retry, and permits retry for request failures', async () => {
  let reject!: (reason: unknown) => void
  read.mockReturnValueOnce(new Promise((_, fail) => { reject = fail }))
  const ui = setup()
  toggle(ui.outer(), true); toggle(ui.section(), true)
  expect(screen.getByRole('status')).toHaveTextContent('加载中')
  await act(async () => reject(new ApiError('denied', 403)))
  expect(await screen.findByText('无权查看')).toBeVisible()
  expect(screen.queryByRole('button')).toBeNull()
  read.mockRejectedValueOnce(Error('offline')).mockResolvedValueOnce({ text: 'retried' })
  ui.rerender(ui.view('retry-session'))
  toggle(ui.outer(), true); toggle(ui.section(), true)
  await screen.findByRole('alert')
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  expect(await screen.findByText('retried')).toBeVisible()
})
it('renders a delta with no changes quietly, including when no section renderer is mounted', () => {
  const delta = message()
  delta.systemContext = { sessionId: 'session', baseline: false, sections: [{ name: 'custom', bytes: 1 }], removedSections: [], addedTools: 0, removedTools: 0 }
  render(<SystemContextBlock message={delta} />)
  expect(screen.getByText(/上下文/)).not.toHaveTextContent('首次')
  expect(screen.getByText(/上下文/)).not.toHaveTextContent('工具')
  toggle(document.querySelector('details')!, true)
  expect(read).not.toHaveBeenCalled()
})

it('formats summary separators, omits zero tool deltas and displays kilobytes', () => {
  const baseline = message()
  baseline.systemContext = {
    sessionId: 'session', baseline: true,
    sections: [{ name: '1-role', bytes: 2048 }], removedSections: [], addedTools: 2, removedTools: 0,
  }
  const client = new QueryClient()
  const { rerender } = render(<QueryClientProvider client={client}><SystemContextProvider>
    <SystemContextBlock message={baseline} />
  </SystemContextProvider></QueryClientProvider>)
  expect(screen.getByText('上下文 · 首次 · 角色 · 工具 +2')).toBeVisible()
  toggle(document.querySelector('details')!, true)
  expect(screen.getByText('角色 · 2.0 KB')).toBeVisible()
  const delta = { ...baseline, systemContext: { ...baseline.systemContext!, baseline: false, sections: [], removedSections: ['1-role'], addedTools: 0, removedTools: 1 } }
  rerender(<QueryClientProvider client={client}><SystemContextProvider>
    <SystemContextBlock message={delta} />
  </SystemContextProvider></QueryClientProvider>)
  expect(screen.getByText('上下文 · −角色 · 工具 −1')).toBeVisible()
})

it('reads the skills of a turn from its SYSTEM section and keeps private text hidden', async () => {
  read.mockResolvedValueOnce({ text: '<name>review</name>' }).mockRejectedValueOnce(new ApiError('denied', 403))
  const event = (entryId: string | null) => <QueryClientProvider client={new QueryClient()}><SystemContextProvider>
    <ThreadEventDetail key={entryId} onClose={() => {}} record={{
      id: 'event', source: 'entry', entryId: 'message', turnStartEntryId: 'turn', turnNumber: 1, kind: 'USER_MESSAGE',
      status: 'completed', title: 'USER', summary: '', createdAt: 1, details: [], rawJson: null,
      turnSkills: entryId ? { sessionId: 'session', entryId, bytes: 10 } : null,
    }} />
  </SystemContextProvider></QueryClientProvider>
  const { rerender } = render(event('system-1'))
  expect(read).not.toHaveBeenCalled()
  toggle(document.querySelector('details')!, true)
  expect(await screen.findByText('<name>review</name>')).toBeVisible()
  expect(read.mock.calls[0].slice(0, 3)).toEqual(['session', 'system-1', '4-skills'])

  rerender(event('system-2'))
  toggle(document.querySelector('details')!, true)
  expect(await screen.findByText('无权查看')).toBeVisible()
  expect(document.querySelector('details pre')).toBeNull()

  rerender(event(null))
  expect(screen.getByRole('region', { name: '本轮技能' })).toHaveTextContent('无')
})
