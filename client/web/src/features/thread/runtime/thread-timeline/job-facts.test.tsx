import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { parseJobReceipt, parseJobStarted, parseJobWaitReminder, type JobReceipt } from './job-facts'
import { projectNotificationEntry } from './entry-event-projection'
import { JobReceiptCard } from '../thread-panel/messages/JobReceiptCard'
import { ThreadNavigationContext } from '../panes/thread-navigation-context'
import { NotificationEntryBlock } from '../thread-panel/messages/NotificationEntryBlock'
import { setLocale } from '@/shared/i18n'

const receipt: JobReceipt = { source: 'KK', jobId: '101', kind: 'SUBAGENT', status: 'COMPLETED', title: 'Inspect workspace', toolCallId: 'call', agent: 'Coder', childThreadId: 'child', report: '**Report**', error: null }
describe('job facts', () => {
  it('projects structured receipt facts independently of model-visible text', () => {
    const entry = { entryId: 'entry', entryType: 'NOTIFICATION' as const, sessionId: 'session', parentEntryId: null, payload: {}, createdAt: 1, usageCost: null }
    const projected = projectNotificationEntry(entry, { kind: 'JOB_RESULT', job: receipt })
    expect(projected.notification.job).toEqual(receipt)
    expect(projected.notification.waitReminder).toBeNull()
    expect(projected.title).toBe('任务结果')
    expect(projected.text).toBe('该通知没有附带文本内容。')
  })
  it('parses receipts and all terminal states', () => {
    for (const status of ['COMPLETED', 'FAILED', 'TIMED_OUT', 'CANCELLED', 'UNKNOWN'] as const) expect(parseJobReceipt({ ...receipt, status })).toEqual({ ...receipt, status })
    expect(parseJobReceipt({ source: 'NATIVE', jobId: 'job/x', kind: 'SHELL', status: 'COMPLETED', title: 'Done' })).toEqual({ source: 'NATIVE', jobId: 'job/x', kind: 'SHELL', status: 'COMPLETED', title: 'Done', toolCallId: null, agent: null, childThreadId: null, report: null, error: null })
    expect(parseJobReceipt({ ...receipt, error: undefined })?.error).toBeNull()
    expect(parseJobReceipt({ ...receipt, agent: undefined })?.agent).toBeNull()
    expect(parseJobReceipt({ ...receipt, toolCallId: null, childThreadId: null, report: null })).not.toBeNull()
  })
  it('rejects invalid receipt fields and active states', () => {
    for (const value of [null, [], '', ...Object.keys(receipt).map((key) => ({ ...receipt, [key]: 42 })), { ...receipt, jobId: ' ' }, { ...receipt, jobId: '001' }, { ...receipt, source: undefined }, { ...receipt, title: '' }, { ...receipt, status: 'RUNNING' }, { ...receipt, status: 'STOPPING' }, { ...receipt, status: 'BAD' }, { ...receipt, kind: 'BAD' }]) expect(parseJobReceipt(value)).toBeNull()
  })
  it('parses started jobs with optional fields and rejects wrong types', () => {
    const started = { kind: 'job.started', jobId: '101', jobKind: 'SHELL', title: 'Tests' }
    expect(parseJobStarted(started)).toEqual(started)
    expect(parseJobStarted({ ...started, agent: 'Coder', threadId: '9007199254740993', deadlineAt: 100 })).toEqual({ ...started, threadId: '9007199254740993', deadlineAt: 100 })
    for (const value of [null, {}, { ...started, kind: 'other' }, { ...started, jobId: '' }, { ...started, title: '' }, { ...started, jobKind: 'BAD' }, { ...started, threadId: 1 }, { ...started, deadlineAt: '1' }, { ...started, deadlineAt: Infinity }]) expect(parseJobStarted(value)).toBeNull()
  })
  it('parses a wait reminder and rejects malformed elapsed values and empty job snapshots', () => {
    const jobs = [{ id: 'job', kind: 'SHELL', elapsedMinutes: 5, title: 'Tests' }]
    expect(parseJobWaitReminder({ elapsedMinutes: 2, jobs })).toEqual({ elapsedMinutes: 2, jobs })
    for (const value of [null, { elapsedMinutes: 2, jobs: [] }, { elapsedMinutes: -1, jobs },
      { elapsedMinutes: '2', jobs }, { elapsedMinutes: 2, jobs: [{ ...jobs[0], elapsedMinutes: 2.5 }] }]) {
      expect(parseJobWaitReminder(value)).toBeNull()
    }
  })
})
describe('structured job receipts', () => {
  it('renders JOB_WAIT_REMINDER from the wait snapshot in zh-CN and en-US', () => {
    const notification = { kind: 'JOB_WAIT_REMINDER', sourceThreadId: null, job: null, waitReminder: { elapsedMinutes: 2, jobs: [{ id: 'job', kind: 'SHELL' as const, elapsedMinutes: 5, title: 'Tests' }] } }
    const message = { id: 'entry', subjectEntryId: 'entry', createdAt: 1, role: 'entry' as const, kind: 'notification' as const, notification, title: '任务等待提醒', text: '该通知没有附带文本内容。' }
    const view = render(<NotificationEntryBlock notification={notification} message={message} />)
    fireEvent.click(view.container.querySelector('button')!)
    expect(view.container.textContent).toContain('已等待任务 2 分钟')
    view.unmount()
    setLocale('en-US')
    const english = render(<NotificationEntryBlock notification={notification} message={message} />)
    fireEvent.click(english.container.querySelector('button')!)
    expect(english.container.textContent).toContain('Waiting for jobs for 2 min')
    expect(english.container.textContent).toContain('Tests · 5 min')
  })
  it('renders unknown and malformed notifications with the empty-text fallback', () => {
    for (const kind of ['UNKNOWN', 'JOB_RESULT', 'JOB_WAIT_REMINDER']) {
      const notification = { kind, sourceThreadId: null, job: null, waitReminder: null }
      const { container, unmount } = render(<NotificationEntryBlock notification={notification} message={{ id: 'entry', subjectEntryId: 'entry', createdAt: 1, role: 'entry', kind: 'notification', notification, title: '通知', text: '该通知没有附带文本内容。' }} />)
      fireEvent.click(container.querySelector('button')!)
      expect(container.textContent).toContain('该通知没有附带文本内容。')
      expect(container.querySelector('.thread-job-receipt')).toBeNull()
      unmount()
    }
  })
  it('selects the receipt card only for valid JOB_RESULT data', () => {
    const notification = { kind: 'JOB_RESULT', sourceThreadId: null, job: receipt, waitReminder: null }
    const { container } = render(<NotificationEntryBlock notification={notification} message={{ id: 'entry', subjectEntryId: 'entry', createdAt: 1, role: 'entry', kind: 'notification', notification, title: '任务结果', text: '该通知没有附带文本内容。' }} />)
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
    render(<JobReceiptCard job={{ ...receipt, status, error: 'Permission denied', childThreadId: null }} />)
    expect(screen.getByText('Permission denied')).toBeVisible()
    expect(screen.queryByRole('button', { name: '查看执行' })).not.toBeInTheDocument()
  })
  it('shows the receipt Agent name and falls back to Task when missing', () => {
    const view = render(<JobReceiptCard job={receipt} />)
    expect(screen.getByText('Coder')).toBeVisible()
    view.rerender(<JobReceiptCard job={{ ...receipt, agent: null }} />)
    expect(screen.getByText('任务')).toBeVisible()
  })
  it('uses shell fallback identity and cancellation styling', () => {
    const { container } = render(<JobReceiptCard job={{ ...receipt, kind: 'SHELL', agent: null, status: 'CANCELLED', error: 'User stopped', report: null, childThreadId: null }} />)
    expect(screen.getByText('命令')).toBeVisible()
    expect(container.querySelector('.thread-job-receipt-cancelled')).not.toBeNull()
    fireEvent.click(container.querySelector('button')!)
    expect(screen.getByText('User stopped')).toBeVisible()
  })
  it('renders malformed job notifications with the empty-text fallback', () => {
    const { container } = render(<NotificationEntryBlock notification={{ kind: 'JOB_RESULT', sourceThreadId: null, job: null, waitReminder: null }} message={{ id: 'notification', subjectEntryId: 'entry', createdAt: 1, role: 'entry', kind: 'notification', notification: { kind: 'JOB_RESULT', sourceThreadId: null, job: null, waitReminder: null }, title: '通知', text: '该通知没有附带文本内容。' }} />)
    fireEvent.click(container.querySelector('button')!)
    expect(screen.getByText('该通知没有附带文本内容。')).toBeVisible()
  })
})
