import { describe, expect, it } from 'vitest'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline'
import type { EntryNotificationMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import type {
  HarnessSessionEntryDTO,
  HarnessThreadCommandDTO,
} from '@/shared/api/generated/contracts'

const jobReceipt = {
  source: 'KK', jobId: '101',
  kind: 'SUBAGENT',
  status: 'COMPLETED',
  title: 'child finished',
  agent: 'child-agent',
  childThreadId: 'child-thread-1',
  report: 'report',
}

function notificationEntry(
  kind: string,
  fields: Record<string, unknown>,
  entryId = `entry-${kind}`,
): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: 'session-1',
    parentEntryId: null,
    entryType: 'NOTIFICATION',
    payload: {
      notificationId: `notification-${entryId}`,
      kind,
      sourceThreadId: 'child-thread-1',
      ...fields,
    },
    createdAt: 1785232800000,
    usageCost: null,
  }
}

function userEntry(text: string, entryId: string): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: 'session-1',
    parentEntryId: null,
    entryType: 'MESSAGE',
    payload: {
      message: { role: 'USER', contents: [{ type: 'text', text }] },
    },
    createdAt: 1785232800000,
    usageCost: null,
  }
}

function queuedCommand(
  type: 'USER_MESSAGE' | 'NOTIFICATION',
  text: string,
  sequence: string,
): HarnessThreadCommandDTO {
  return {
    threadId: 'thread-1',
    sequence,
    type,
    state: 'QUEUED',
    idempotencyKey: `queued-${type}-${sequence}`,
    payload: type === 'USER_MESSAGE'
      ? { message: { role: 'USER', contents: [{ type: 'text', text }] } }
      : { notificationId: `notification-${sequence}`, kind: 'JOB_RESULT', sourceThreadId: 'child-thread-1', job: jobReceipt },
    cancelledAt: null,
    createdAt: 1785232801000,
  }
}

function notificationMessages(messages: ReturnType<typeof buildThreadTimeline>['messages']) {
  return messages.filter(
    (message): message is EntryNotificationMessage =>
      message.role === 'entry' && message.kind === 'notification',
  )
}

describe('NOTIFICATION timeline projection', () => {
  it('projects a durable NOTIFICATION entry from structured fields', () => {
    const timeline = buildThreadTimeline(
      [userEntry('hello', 'entry-user-1'), notificationEntry('JOB_RESULT', { job: jobReceipt })],
      [],
      [],
    )

    const notifications = notificationMessages(timeline.messages)
    expect(notifications).toHaveLength(1)
    expect(notifications[0]).toMatchObject({
      kind: 'notification',
      title: '任务结果',
      text: '该通知没有附带文本内容。',
      notification: {
        kind: 'JOB_RESULT',
        sourceThreadId: 'child-thread-1',
        waitReminder: null,
        job: {
          source: 'KK', jobId: '101',
          kind: 'SUBAGENT',
          status: 'COMPLETED',
          title: 'child finished',
          toolCallId: null,
          agent: 'child-agent',
          childThreadId: 'child-thread-1',
          report: 'report',
          error: null,
        },
      },
    })
    expect(timeline.messages.some((message) => message.role === 'user')).toBe(true)
  })

  it('distinguishes the JOB_RESULT and JOB_WAIT_REMINDER notification kinds', () => {
    const timeline = buildThreadTimeline(
      [
        notificationEntry('JOB_RESULT', { job: jobReceipt }, 'entry-a'),
        notificationEntry('JOB_WAIT_REMINDER', { waitReminder: { elapsedMinutes: 2, jobs: [{ id: 'job', kind: 'SHELL', elapsedMinutes: 5, title: null }] } }, 'entry-b'),
      ],
      [],
      [],
    )

    const notifications = notificationMessages(timeline.messages)
    expect(notifications.map((message) => message.title)).toEqual(['任务结果', '任务等待提醒'])
    expect(notifications[1]?.notification.waitReminder).toEqual({ elapsedMinutes: 2, jobs: [{ id: 'job', kind: 'SHELL', elapsedMinutes: 5, title: null }] })
  })

  it('keeps two receipts from the same source thread as separate entries', () => {
    const timeline = buildThreadTimeline(
      [
        notificationEntry('JOB_RESULT', { job: { ...jobReceipt, jobId: '102', report: 'first report' } }, 'entry-a'),
        notificationEntry('JOB_RESULT', { job: { ...jobReceipt, jobId: '103', report: 'second report' } }, 'entry-b'),
      ],
      [],
      [],
    )

    const notifications = notificationMessages(timeline.messages)
    expect(notifications).toHaveLength(2)
    expect(notifications.map((message) => message.subjectEntryId)).toEqual(['entry-a', 'entry-b'])
    expect(notifications.map((message) => message.notification.job?.jobId)).toEqual(['102', '103'])
  })

  it('does not assume an unknown notification kind is a subagent result', () => {
    const timeline = buildThreadTimeline(
      [notificationEntry('SOMETHING_ELSE', {}, 'entry-x')],
      [],
      [],
    )

    expect(notificationMessages(timeline.messages)).toMatchObject([
      {
        kind: 'notification',
        title: '系统通知',
        text: '该通知没有附带文本内容。',
        notification: { kind: 'SOMETHING_ELSE', sourceThreadId: 'child-thread-1', job: null, waitReminder: null },
      },
    ])
  })

  it('projects malformed structured notifications with empty structured facts', () => {
    const timeline = buildThreadTimeline(
      [
        notificationEntry('JOB_RESULT', { job: null }, 'entry-bad-job'),
        notificationEntry('JOB_WAIT_REMINDER', { waitReminder: { elapsedMinutes: -1, jobs: [] } }, 'entry-bad-budget'),
      ],
      [],
      [],
    )

    const notifications = notificationMessages(timeline.messages)
    expect(notifications.map((message) => message.title)).toEqual(['任务结果', '任务等待提醒'])
    expect(notifications.map((message) => message.text)).toEqual(['该通知没有附带文本内容。', '该通知没有附带文本内容。'])
    expect(notifications.map((message) => message.notification)).toEqual([
      { kind: 'JOB_RESULT', sourceThreadId: 'child-thread-1', job: null, waitReminder: null },
      { kind: 'JOB_WAIT_REMINDER', sourceThreadId: 'child-thread-1', job: null, waitReminder: null },
    ])
  })

  it('keeps a queued NOTIFICATION out of the editable queue while a queued USER_MESSAGE stays editable', () => {
    const timeline = buildThreadTimeline(
      [],
      [
        queuedCommand('NOTIFICATION', 'system fact', '1'),
        queuedCommand('USER_MESSAGE', 'human input', '2'),
      ],
      [],
    )

    expect(timeline.queuedMessages.map((message) => message.text)).toEqual(['human input'])
    expect(timeline.messages.some((message) => message.role === 'entry' && message.text === 'system fact')).toBe(false)
    expect(timeline.hasPendingInputs).toBe(true)
  })

  it('reports no pending human input when only a queued NOTIFICATION exists', () => {
    const timeline = buildThreadTimeline([], [queuedCommand('NOTIFICATION', 'system fact', '1')], [])

    expect(timeline.queuedMessages).toEqual([])
    expect(timeline.hasPendingInputs).toBe(false)
  })
})
