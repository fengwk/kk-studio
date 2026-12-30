import { fireEvent, render, screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import type { HarnessJobDTO } from '@/shared/api/generated/contracts'
import { JobViewsContext } from './JobViewsContext'
import { LiveJobs } from './LiveJobs'
const job: HarnessJobDTO = { waitingJobs: null, source: 'KK', jobId: '101', kind: 'SHELL', status: 'RUNNING', title: 'Build', toolCallId: 'call', agent: null, model: null, activity: null, turns: null, toolCalls: null, childThreadId: null, startedAt: 1, deadlineAt: null, stoppable: true }
it('exposes snapshot jobs outside loaded history and stops them with the current execution', () => {
  const stop = vi.fn().mockResolvedValue(undefined)
  render(<JobViewsContext.Provider value={{ jobs: [job], byToolCall: new Map(), anchoredReceipts: new Set(), receiptTargets: new Map(), threadId: 'thread', controlId: 'turn', onCancelJob: stop }}><LiveJobs /></JobViewsContext.Provider>)
  fireEvent.click(screen.getByText('后台任务（1）'))
  fireEvent.click(screen.getByRole('button', { name: '停止' }))
  expect(stop).toHaveBeenCalledWith({ source: 'KK', jobId: '101' })
})
it('does not repeat already loaded dispatch cards', () => {
  const { container } = render(<JobViewsContext.Provider value={{ jobs: [job], byToolCall: new Map([['call', { ...job, endedAt: null, report: null, error: null }]]), anchoredReceipts: new Set(), receiptTargets: new Map() }}><LiveJobs /></JobViewsContext.Provider>)
  expect(container).toBeEmptyDOMElement()
})

it('does not hide an unanchored native job when a KK dispatch has the same ID', () => {
  render(<JobViewsContext.Provider value={{ jobs: [job, { ...job, source: 'NATIVE', title: 'Missing' }], byToolCall: new Map([['call', { ...job, endedAt: null, report: null, error: null }]]), anchoredReceipts: new Set(), receiptTargets: new Map() }}><LiveJobs /></JobViewsContext.Provider>)
  expect(screen.getByText('后台任务（1）')).toBeInTheDocument()
  fireEvent.click(screen.getByText('后台任务（1）'))
  // 没有派发命令可用时标题即命令位，不重复显示。
  expect(screen.getByText('$ Missing')).toBeVisible()
  expect(screen.getAllByText(/Missing/)).toHaveLength(1)
  expect(screen.queryByText(/Build/)).not.toBeInTheDocument()
})
