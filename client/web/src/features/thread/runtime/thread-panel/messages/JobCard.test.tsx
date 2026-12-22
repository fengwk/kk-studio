import { JobClock } from './JobClock'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { JobCardView } from '../../thread-timeline/job-views'
import type { ToolDialogueMessage } from '../../thread-timeline/thread-timeline-types'
import { JobViewsProvider } from './JobViewsProvider'
import { JobCard } from './JobCard'
import { JobReceiptCard } from './JobReceiptCard'
import { JobViewsContext, jobAnchorId } from './JobViewsContext'
import { ThreadNavigationContext } from '../../panes/thread-navigation-context'

const cancel = vi.fn<(jobId: string) => Promise<void>>()
const call: ToolDialogueMessage = { id: 'call', subjectEntryId: 'entry', callIdentity: 'entry:0', createdAt: 100, role: 'tool', phase: 'call', toolCallId: 'tool', toolName: 'task', rendererKey: 'task', arguments: '{"prompt":"Inspect workspace"}', contents: [] }
const job: JobCardView = { waitingJobs: null, jobId: 'job', kind: 'SUBAGENT', status: 'RUNNING', title: 'Inspect', agent: 'Coder', model: 'model', activity: 'Reading', turns: 2, toolCalls: 3, childThreadId: null, startedAt: 0, deadlineAt: null, endedAt: null, report: null, error: null, stoppable: true }
function mount(view = job) {
  return render(<JobViewsContext.Provider value={{ byToolCall: new Map(), anchoredReceipts: new Set(), receiptTargets: new Map(), jobs: [], threadId: 'thread', turnId: 'turn', onCancelJob: cancel }}><JobCard job={view} call={call} identity="entry:0" /></JobViewsContext.Provider>)
}
afterEach(() => { vi.useRealTimers(); vi.resetAllMocks() })
describe('JobCard', () => {
  it('localizes waiting background jobs instead of showing a backend sentence', () => {
    mount({ ...job, activity: null, waitingJobs: 2 });
    expect(screen.getByText(/等待 2 个后台任务/)).toBeInTheDocument();
  })
  it('renders without job runtime for portable read-only panels', () => {
    render(<JobViewsProvider messages={[]}><JobCard job={{ ...job, activity: null, model: null, turns: null, toolCalls: null }} call={call} identity="entry:0" /></JobViewsProvider>)
    expect(screen.getByRole('button', { name: '停止' })).toBeDisabled()
  })
  it('shows activity only while active and expands prompt and safe report', () => {
    const { container } = mount({ ...job, status: 'COMPLETED', endedAt: 1000, report: '**Done**' })
    expect(screen.queryByText(/Reading/)).not.toBeInTheDocument()
    expect(screen.queryByText('Done')).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: '展开详情' }))
    expect(screen.getByText('Done')).toBeVisible()
    expect(screen.getByText('Inspect workspace')).toBeVisible()
    expect(container.querySelector('[aria-live]')?.textContent).toBe('')
  })
  it('keeps command output lines instead of rendering them as Markdown', () => {
    const shellCall = { ...call, toolName: 'shell', rendererKey: 'shell', arguments: '{"command":"npm test\\nnpm run lint","background":true}' }
    const { container } = render(<JobViewsProvider messages={[]}><JobCard job={{ ...job, kind: 'SHELL', status: 'COMPLETED', agent: null, endedAt: 1000, report: '# first\nsecond' }} call={shellCall} identity="entry:0" /></JobViewsProvider>)
    fireEvent.click(screen.getByRole('button', { name: '展开详情' }))
    expect(Array.from(container.querySelectorAll('pre'), node => node.textContent)).toEqual(['npm test\nnpm run lint', '# first\nsecond'])
    expect(container.textContent).not.toContain('"background"')
  })
  it.each(['FAILED', 'TIMED_OUT', 'UNKNOWN', 'CANCELLED', 'STOPPING'] as const)('renders %s', (status) => {
    mount({ ...job, status, error: 'First line\nFull error' })
    if (status === 'FAILED' || status === 'TIMED_OUT' || status === 'UNKNOWN') expect(screen.getByRole('alert')).toHaveTextContent('First line')
    if (status === 'STOPPING') expect(screen.getByRole('button', { name: '正在停止' })).toBeDisabled()
  })
  it('cancels once during a pending request and displays failures', async () => {
    let reject!: (cause: Error) => void
    cancel.mockReturnValue(new Promise((_, fail) => { reject = fail }))
    mount()
    const stop = screen.getByRole('button', { name: '停止' })
    fireEvent.click(stop)
    fireEvent.click(stop)
    expect(cancel).toHaveBeenCalledTimes(1)
    expect(cancel).toHaveBeenCalledWith('job')
    await act(async () => reject(new Error('Cannot stop')))
    expect(screen.getByRole('alert')).toHaveTextContent('Cannot stop')
    cancel.mockResolvedValue()
    fireEvent.click(screen.getByRole('button', { name: '停止' }))
    await waitFor(() => expect(screen.getByRole('button', { name: '停止' })).toBeEnabled())
  })
  it('shows the shell elapsed time and frozen deadline', () => {
    mount({ ...job, kind: 'SHELL', startedAt: 0, endedAt: 5000, deadlineAt: 60000, status: 'COMPLETED' })
    expect(screen.getByText('5s / 1m')).toBeVisible()
  })
  it('ticks locally, pauses while hidden, and does not rerender the parent', () => {
    vi.useFakeTimers()
    vi.setSystemTime(5000)
    let renders = 0
    function Parent() { renders++; return <JobCard job={job} call={call} identity="entry:0" /> }
    const { container } = render(<JobClock active><Parent /></JobClock>)
    const before = container.textContent
    act(() => vi.advanceTimersByTime(2000))
    expect(renders).toBe(1)
    expect(container.textContent).not.toBe(before)
    const visibility = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true)
    act(() => document.dispatchEvent(new Event('visibilitychange')))
    const hidden = container.textContent
    act(() => vi.advanceTimersByTime(2000))
    expect(container.textContent).toBe(hidden)
    visibility.mockRestore()
  })
  it('announces only status changes and opens child execution', () => {
    const open = vi.fn()
    const { container, rerender } = render(<ThreadNavigationContext.Provider value={open}><JobCard job={{ ...job, childThreadId: 'child', activity: null, model: null, turns: null, toolCalls: null }} call={call} identity="entry:0" /></ThreadNavigationContext.Provider>)
    fireEvent.click(screen.getByRole('button', { name: '查看执行' }))
    expect(open).toHaveBeenCalledWith('child')
    rerender(<ThreadNavigationContext.Provider value={open}><JobCard job={{ ...job, status: 'COMPLETED', startedAt: null }} call={call} identity="entry:0" /></ThreadNavigationContext.Provider>)
    expect(container.querySelector('[aria-live]')).toHaveTextContent('已完成')
  })
  it('renders shell identity and anchored receipts focus the dispatch', () => {
    const scroll = vi.fn()
    const element = document.createElement('div')
    element.id = jobAnchorId('entry:0'); element.tabIndex = -1; element.scrollIntoView = scroll
    document.body.append(element)
    const { unmount } = render(<JobViewsContext.Provider value={{ jobs: [], byToolCall: new Map(), anchoredReceipts: new Set(['receipt']), receiptTargets: new Map([['receipt', 'entry:0']]) }}><JobReceiptCard messageId="receipt" job={{ jobId: 'job', kind: 'SHELL', status: 'COMPLETED', title: 'Done', agent: null, toolCallId: 'tool', childThreadId: null, report: 'Hidden', error: null }} /></JobViewsContext.Provider>)
    fireEvent.click(screen.getByRole('button'))
    expect(scroll).toHaveBeenCalledOnce()
    expect(document.activeElement).toBe(element)
    expect(screen.queryByText('Hidden')).not.toBeInTheDocument()
    unmount(); element.remove()
    render(<JobViewsProvider messages={[call]} runtime={{ jobs: [] }}><JobCard job={{ ...job, kind: 'SHELL', agent: null, status: 'COMPLETED', startedAt: null }} call={{ ...call, toolName: 'shell', arguments: '{"command":"npm test\\necho done"}' }} identity="shell" /></JobViewsProvider>)
    expect(screen.getByText('$ npm test')).toBeVisible()
  })
})
