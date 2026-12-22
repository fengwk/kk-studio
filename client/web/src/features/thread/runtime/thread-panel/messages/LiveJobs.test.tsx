import { fireEvent, render, screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import type { HarnessJobDTO } from '@/shared/api/generated/contracts'
import { JobViewsContext } from './JobViewsContext'
import { LiveJobs } from './LiveJobs'
const job: HarnessJobDTO = { waitingJobs: null, jobId: 'job', kind: 'SHELL', status: 'RUNNING', title: 'Build', toolCallId: 'call', agent: null, model: null, activity: null, turns: null, toolCalls: null, childThreadId: null, startedAt: 1, deadlineAt: null, stoppable: true }
it('exposes snapshot jobs outside loaded history and stops them with the current execution', () => {
  const stop = vi.fn().mockResolvedValue(undefined)
  render(<JobViewsContext.Provider value={{ jobs: [job], byToolCall: new Map(), anchoredReceipts: new Set(), receiptTargets: new Map(), threadId: 'thread', turnId: 'turn', onCancelJob: stop }}><LiveJobs /></JobViewsContext.Provider>)
  fireEvent.click(screen.getByText('后台任务（1）'))
  fireEvent.click(screen.getByRole('button', { name: '停止' }))
  expect(stop).toHaveBeenCalledWith('job')
})
it('does not repeat already loaded dispatch cards', () => {
  const { container } = render(<JobViewsContext.Provider value={{ jobs: [job], byToolCall: new Map([['call', { ...job, endedAt: null, report: null, error: null }]]), anchoredReceipts: new Set(), receiptTargets: new Map() }}><LiveJobs /></JobViewsContext.Provider>)
  expect(container).toBeEmptyDOMElement()
})

it('counts and renders only unanchored jobs in a mixed history window', () => {
  render(<JobViewsContext.Provider value={{ jobs: [job, { ...job, jobId: 'missing', title: 'Missing' }], byToolCall: new Map([['call', { ...job, endedAt: null, report: null, error: null }]]), anchoredReceipts: new Set(), receiptTargets: new Map() }}><LiveJobs /></JobViewsContext.Provider>)
  expect(screen.getByText('后台任务（1）')).toBeInTheDocument()
  expect(screen.queryByTitle('$ Build · Build · 运行中')).not.toBeInTheDocument()
  fireEvent.click(screen.getByText('后台任务（1）'))
  // 没有派发命令可用时标题即命令位，不重复显示。
  expect(screen.getByText('$ Missing')).toBeVisible()
  expect(screen.getAllByText(/Missing/)).toHaveLength(1)
})
