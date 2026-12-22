import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { parseJobReceipt, parseJobStarted, type JobReceipt } from './job-facts'
import { projectNotificationEntry } from './entry-event-projection'
import { JobReceiptCard } from '../thread-panel/messages/JobReceiptCard'
import { ThreadNavigationContext } from '../panes/thread-navigation-context'
import { NotificationEntryBlock } from '../thread-panel/messages/NotificationEntryBlock'

const receipt: JobReceipt = { jobId: 'job', kind: 'SUBAGENT', status: 'COMPLETED', title: 'Inspect workspace', toolCallId: 'call', agent: 'Coder', childThreadId: 'child', report: '**Report**', error: null }
describe('job facts', () => {
  it('projects structured receipt facts independently of model-visible text', () => {
    const entry = { entryId: 'entry', entryType: 'NOTIFICATION' as const, sessionId: 'session', parentEntryId: null, payload: {}, createdAt: 1, usageCost: null }
    const projected = projectNotificationEntry(entry, { kind: 'JOB_RESULT', job: receipt, message: { contents: [{ type: 'text', text: 'model-visible summary' }] } })
    expect(projected.notification.job).toEqual(receipt)
    expect(projected.title).toBe('任务结果')
    expect(projected.text).toBe('model-visible summary')
  })
  it('parses receipts and all terminal states', () => {
    for (const status of ['COMPLETED', 'FAILED', 'TIMED_OUT', 'CANCELLED', 'UNKNOWN'] as const) expect(parseJobReceipt({ ...receipt, status })).toEqual({ ...receipt, status })
    expect(parseJobReceipt({ jobId: 'job', kind: 'SHELL', status: 'COMPLETED', title: 'Done' })).toEqual({ jobId: 'job', kind: 'SHELL', status: 'COMPLETED', title: 'Done', toolCallId: null, agent: null, childThreadId: null, report: null, error: null })
    expect(parseJobReceipt({ ...receipt, error: undefined })?.error).toBeNull()
    expect(parseJobReceipt({ ...receipt, agent: null, toolCallId: null, childThreadId: null, report: null })).not.toBeNull()
  })
  it('rejects invalid receipt fields and active states', () => {
    for (const value of [null, [], '', ...Object.keys(receipt).map((key) => ({ ...receipt, [key]: 42 })), { ...receipt, jobId: ' ' }, { ...receipt, title: '' }, { ...receipt, status: 'RUNNING' }, { ...receipt, status: 'STOPPING' }, { ...receipt, status: 'BAD' }, { ...receipt, kind: 'BAD' }]) expect(parseJobReceipt(value)).toBeNull()
  })
  it('parses started jobs with optional fields and rejects wrong types', () => {
    const started = { kind: 'job.started', jobId: 'job', jobKind: 'SHELL', title: 'Tests' }
    expect(parseJobStarted(started)).toEqual(started)
    expect(parseJobStarted({ ...started, agent: 'Coder', threadId: 'child', deadlineAt: 100 })).toEqual({ ...started, agent: 'Coder', threadId: 'child', deadlineAt: 100 })
    for (const value of [null, {}, { ...started, kind: 'other' }, { ...started, jobId: '' }, { ...started, title: '' }, { ...started, jobKind: 'BAD' }, { ...started, agent: null }, { ...started, threadId: 1 }, { ...started, deadlineAt: '1' }, { ...started, deadlineAt: Infinity }]) expect(parseJobStarted(value)).toBeNull()
  })
})
describe('structured job receipts', () => {
  it.each(['TASK_BUDGET', 'UNKNOWN', 'JOB_RESULT'])('renders %s with and without notification text', (kind) => {
    for (const text of ['**Budget**', '']) {
      const notification = { kind, sourceThreadId: null, job: null }
      const { container, unmount } = render(<NotificationEntryBlock notification={notification} message={{ id: 'entry', subjectEntryId: 'entry', createdAt: 1, role: 'entry', kind: 'notification', notification, title: '通知', text }} />)
      const toggle = container.querySelector('button')
      if (toggle) fireEvent.click(toggle)
      if (kind !== 'TASK_BUDGET' || text) expect(container.textContent).toContain(text ? 'Budget' : '该通知没有附带文本内容。')
      unmount()
    }
  })
  it('selects the receipt card only for valid JOB_RESULT data', () => {
    const notification = { kind: 'JOB_RESULT', sourceThreadId: null, job: receipt }
    const { container } = render(<NotificationEntryBlock notification={notification} message={{ id: 'entry', subjectEntryId: 'entry', createdAt: 1, role: 'entry', kind: 'notification', notification, title: '任务结果', text: 'not the report' }} />)
    expect(container.querySelector('.thread-job-receipt')).not.toBeNull()
  })
  it('expands safe report Markdown and independently opens its child', () => {
    const open = vi.fn()
    render(<ThreadNavigationContext.Provider value={open}><JobReceiptCard job={receipt} /></ThreadNavigationContext.Provider>)
    expect(screen.queryByText('Report')).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: '查看执行' }))
    expect(open).toHaveBeenCalledWith('child')
    fireEvent.click(screen.getByRole('button', { name: '展开详情' }))
    expect(screen.getByText('Report')).toBeVisible()
  })
  it.each(['FAILED', 'TIMED_OUT', 'UNKNOWN'] as const)('shows %s errors while collapsed', (status) => {
    render(<JobReceiptCard job={{ ...receipt, status, error: 'Permission denied', childThreadId: null, agent: null }} />)
    expect(screen.getByText('Permission denied')).toBeVisible()
    expect(screen.queryByRole('button', { name: '查看执行' })).not.toBeInTheDocument()
  })
  it('uses shell fallback identity and cancellation styling', () => {
    const { container } = render(<JobReceiptCard job={{ ...receipt, kind: 'SHELL', agent: null, status: 'CANCELLED', error: 'User stopped', report: null, childThreadId: null }} />)
    expect(screen.getByText('命令')).toBeVisible()
    expect(container.querySelector('.thread-job-receipt-cancelled')).not.toBeNull()
    fireEvent.click(container.querySelector('button')!)
    expect(screen.getByText('User stopped')).toBeVisible()
  })
  it('renders malformed job notifications as unknown raw text', () => {
    const { container } = render(<NotificationEntryBlock notification={{ kind: 'JOB_RESULT', sourceThreadId: null, job: null }} message={{ id: 'notification', subjectEntryId: 'entry', createdAt: 1, role: 'entry', kind: 'notification', notification: { kind: 'JOB_RESULT', sourceThreadId: null, job: null }, title: '通知', text: '<raw receipt>' }} />)
    fireEvent.click(container.querySelector('button')!)
    expect(screen.getByText('<raw receipt>')).toBeVisible()
  })
})
