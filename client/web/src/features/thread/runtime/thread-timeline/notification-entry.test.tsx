import { describe, expect, it } from 'vitest'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline'
import type { EntryEventDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import type {
  HarnessSessionEntryDTO,
  HarnessThreadCommandDTO,
} from '@/shared/api/generated/contracts'

/** NOTIFICATION Entry：message 是标准 USER AgentMessage，只作为 runtime 上下文事实。 */
function notificationEntry(
  kind: string,
  text: string,
  entryId = `entry-${kind}`,
): HarnessSessionEntryDTO {
  return {
    entryId,
    sessionId: 'session-1',
    parentEntryId: null,
    entryType: 'NOTIFICATION',
    payload: {
      notificationId: `notification-${kind}`,
      kind,
      sourceThreadId: 'child-thread-1',
      message: { role: 'USER', contents: [{ type: 'text', text }] },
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
      : {
          notificationId: `notification-${sequence}`,
          kind: 'JOB_RESULT',
          sourceThreadId: 'child-thread-1',
          message: { role: 'USER', contents: [{ type: 'text', text }] },
        },
    cancelledAt: null,
    createdAt: 1785232801000,
  }
}

function notificationMessages(messages: ReturnType<typeof buildThreadTimeline>['messages']) {
  return messages.filter(
    (message): message is EntryEventDialogueMessage =>
      message.role === 'entry' && message.kind === 'notification',
  )
}

describe('NOTIFICATION timeline projection', () => {
  it('projects a durable NOTIFICATION entry with its kind, source and text', () => {
    // 测试意图：NOTIFICATION 是系统结果事实，必须投影为 notification 条目并保留 kind/sourceThreadId。
    const timeline = buildThreadTimeline(
      [userEntry('hello', 'entry-user-1'), notificationEntry('JOB_RESULT', 'child finished')],
      [],
      [],
    )

    const notifications = notificationMessages(timeline.messages)
    expect(notifications).toHaveLength(1)
    expect(notifications[0]).toMatchObject({
      kind: 'notification',
      title: '系统通知',
      text: 'child finished',
      notification: { kind: 'JOB_RESULT', sourceThreadId: 'child-thread-1', job: null },
    })
    // 普通对话消息仍然保留，且没有被误判为 notification。
    expect(timeline.messages.some((message) => message.role === 'user')).toBe(true)
  })

  it('distinguishes the JOB_RESULT and TASK_BUDGET notification kinds', () => {
    const timeline = buildThreadTimeline(
      [
        notificationEntry('JOB_RESULT', 'child finished', 'entry-a'),
        notificationEntry('TASK_BUDGET', 'budget nearly exhausted', 'entry-b'),
      ],
      [],
      [],
    )

    const titles = notificationMessages(timeline.messages).map((message) => message.title)
    expect(titles).toEqual(['系统通知', '任务预算提醒'])
  })

  it('keeps two receipts from the same source thread as separate entries', () => {
    // 测试意图：同一 subagent 的多次报告都是独立事实，投影不得按 sourceThreadId 去重。
    const timeline = buildThreadTimeline(
      [
        notificationEntry('JOB_RESULT', 'first report', 'entry-a'),
        notificationEntry('JOB_RESULT', 'second report', 'entry-b'),
      ],
      [],
      [],
    )

    const notifications = notificationMessages(timeline.messages)
    expect(notifications).toHaveLength(2)
    expect(notifications.map((message) => message.subjectEntryId)).toEqual(['entry-a', 'entry-b'])
    expect(notifications.map((message) => message.text)).toEqual(['first report', 'second report'])
  })

  it('does not assume an unknown notification kind is a subagent result', () => {
    // 测试意图：未知 kind 保留原文并使用通用系统标题，绝不冒充子代理结果。
    const timeline = buildThreadTimeline(
      [notificationEntry('SOMETHING_ELSE', 'opaque payload', 'entry-x')],
      [],
      [],
    )

    expect(notificationMessages(timeline.messages)).toMatchObject([
      {
        kind: 'notification',
        title: '系统通知',
        text: 'opaque payload',
        notification: { kind: 'SOMETHING_ELSE', sourceThreadId: 'child-thread-1' },
      },
    ])
  })

  it('keeps a queued NOTIFICATION out of the editable queue while a queued USER_MESSAGE stays editable', () => {
    // 测试意图：队列只承载可编辑的人类输入；系统通知不得进入队列、草稿与上下键历史。
    const timeline = buildThreadTimeline(
      [],
      [
        queuedCommand('NOTIFICATION', 'system fact', '1'),
        queuedCommand('USER_MESSAGE', 'human input', '2'),
      ],
      [],
    )

    expect(timeline.queuedMessages.map((message) => message.text)).toEqual(['human input'])
    expect(timeline.queuedMessages.some((message) => message.text === 'system fact')).toBe(false)
    expect(timeline.hasPendingInputs).toBe(true)
  })

  it('reports no pending human input when only a queued NOTIFICATION exists', () => {
    const timeline = buildThreadTimeline([], [queuedCommand('NOTIFICATION', 'system fact', '1')], [])

    expect(timeline.queuedMessages).toEqual([])
    expect(timeline.hasPendingInputs).toBe(false)
  })
})
