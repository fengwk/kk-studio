import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { ThreadWidgetStack } from '@/features/thread/runtime/thread-panel/ThreadWidgetStack'
import { ResourceBlobUrlContext } from '@/features/thread/runtime/thread-panel/messages/ResourceBlobUrlContext'
import { TempAttachmentContext } from '@/features/thread/runtime/thread-panel/messages/TempAttachmentChip'
import { formatThreadStatusLabel } from '@/features/thread/runtime/thread-panel/thread-status-format'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline-builder'
import type { ApplicationEventManager } from '@/platform/app-events/manager'
import { setLocale } from '@/shared/i18n'
import { extractQueuedCustomMessages, type QueuedCustomMessage } from '@/features/thread/runtime/state/queued-custom-messages'

describe('ThreadWidgetStack', () => {
  it('shows the generic working strip when working without custom retry copy', () => {
    render(
      <ThreadWidgetStack
        working
        queuedMessages={[{ idempotencyKey: 'input-1', role: 'user', text: '下一条消息', sequence: '1' }]}
      />,
    )

    expect(screen.getByText('执行中')).toBeInTheDocument()
    expect(screen.getByText('排队中')).toBeInTheDocument()
    expect(screen.getByText('下一条消息')).toBeInTheDocument()
    const workingBox = screen.getByText('执行中').closest('.thread-working')
    const queueBox = screen.getByRole('list', { name: '等待处理的消息' })
    expect(workingBox).not.toBeNull()
    expect(workingBox?.parentElement?.nextElementSibling).toBe(queueBox)
    expect(workingBox).not.toContainElement(queueBox)
  })

  it('renders pure and mixed queued resources in their original order', async () => {
    const fileToken = '00000000-0000-0000-0000-000000000001'
    const timeline = buildThreadTimeline(
      [],
      [{
        threadId: 'thread-1',
        sequence: '1',
        type: 'USER_MESSAGE',
        state: 'QUEUED',
        idempotencyKey: 'input-resource',
        payload: {
          message: {
            role: 'USER',
            contents: [
              { type: 'text', text: 'before' },
              {
                type: 'resource',
                fileToken,
                name: 'asset.png',
                mediaType: 'image/png',
              },
              { type: 'text', text: 'after' },
            ],
          },
        },
        cancelledAt: null,
        createdAt: 1,
      }],
      [],
    )

    render(
      <ResourceBlobUrlContext.Provider value={async (id) => ({
        original: `https://media.test/${id}`,
        preview: `https://media.test/preview/${id}`,
        mediaType: 'image/png',
      })}>
        <ThreadWidgetStack working={false} queuedMessages={timeline.queuedMessages} />
      </ResourceBlobUrlContext.Provider>,
    )

    expect(await screen.findByRole('img', { name: 'asset.png' })).toHaveAttribute(
      'src',
      `https://media.test/preview/${fileToken}`,
    )
    expect(screen.queryByText('资源不可用')).toBeNull()
    const content = screen.getByText('排队中').closest('li')?.querySelector('.thread-input-queue-content')
    expect(content?.children).toHaveLength(3)
    expect(content?.children[0]).toHaveTextContent('before')
    expect(content?.children[1]?.querySelector('img')).toHaveAttribute('alt', 'asset.png')
    expect(content?.children[2]).toHaveTextContent('after')
  })

  it('renders pure and mixed queued temp attachments in their original order', () => {
    const events = { requestFileGrant: vi.fn(), maintainFileGrant: vi.fn() } as unknown as ApplicationEventManager
    render(
      <TempAttachmentContext.Provider value={{
        chatSpaceId: 'space-1',
        events,
        archive: vi.fn(),
        readArchive: async () => null,
      }}>
        <ThreadWidgetStack
          working={false}
          queuedMessages={[{
            idempotencyKey: 'input-temp',
            role: 'user',
            text: 'before after',
            sequence: '1',
            contents: [
              { type: 'text', text: 'before' },
              {
                type: 'temp_file',
                name: 'asset.png',
                receiptId: '4060086272000000001',
              },
              { type: 'text', text: 'after' },
            ],
          }]}
        />
      </TempAttachmentContext.Provider>,
    )

    const content = screen.getByText('排队中').closest('li')?.querySelector('.thread-input-queue-content')
    expect(content?.children).toHaveLength(3)
    expect(content?.children[0]).toHaveTextContent('before')
    expect(content?.children[1]).toHaveClass('resource-attachment-link')
    expect(content?.children[1]).toHaveTextContent('asset.png')
    expect(content?.children[2]).toHaveTextContent('after')
  })

  it('renders queued temp_file attachments with TempAttachmentChip so download and save work', async () => {
    const receiptId = '2004449425989131639'
    const timeline = buildThreadTimeline(
      [],
      [{
        threadId: 'thread-1',
        sequence: '1',
        type: 'USER_MESSAGE',
        state: 'QUEUED',
        idempotencyKey: 'input-temp',
        payload: {
          message: {
            role: 'USER',
            contents: [
              { type: 'text', text: 'look at this' },
              {
                type: 'temp_file',
                receiptId,
                name: 'photo.png',
                relativePath: '.kk-studio/temp/e/7/photo.png',
              },
            ],
          },
        },
        cancelledAt: null,
        createdAt: 1,
      }],
      [],
    )
    const archive = vi.fn().mockResolvedValue(undefined)
    const events = { requestFileGrant: vi.fn(), maintainFileGrant: vi.fn() } as unknown as ApplicationEventManager

    render(
      <TempAttachmentContext.Provider value={{
        chatSpaceId: 'space-1',
        events,
        archive,
        readArchive: async () => null,
      }}>
        <ThreadWidgetStack working queuedMessages={timeline.queuedMessages} />
      </TempAttachmentContext.Provider>,
    )

    expect(screen.getByText('look at this')).toBeInTheDocument()
    const download = screen.getByRole('button', { name: '下载 photo.png' })
    const save = screen.getByRole('button', { name: '保存到会话' })
    expect(download).toBeEnabled()
    expect(save).toBeEnabled()
    expect(screen.queryByText('资源不可用')).toBeNull()

    fireEvent.click(save)
    await waitFor(() => expect(archive).toHaveBeenCalledWith(receiptId, expect.any(AbortSignal)))
    expect(await screen.findByText('已保存到会话')).toBeInTheDocument()
  })

  it('localizes the working strip copy (zh-CN 执行中 / en-US Working...)', () => {
    render(<ThreadWidgetStack working />)
    expect(screen.getByText('执行中')).toBeInTheDocument()
    act(() => setLocale('en-US'))
    expect(screen.getByText('Working...')).toBeInTheDocument()
    act(() => setLocale('zh-CN'))
  })

  it('hides the working strip when idle with no queue', () => {
    const { container } = render(<ThreadWidgetStack working={false} queuedMessages={[]} />)
    expect(container).toBeEmptyDOMElement()
  })

  it('scrolls an overflowing queue to the latest message when new input arrives', () => {
    const firstMessage = {
      idempotencyKey: 'input-1',
      role: 'user' as const,
      text: '第一条消息',
      sequence: '1',
    }
    const { rerender } = render(
      <ThreadWidgetStack working queuedMessages={[firstMessage]} />,
    )
    const queue = screen.getByRole('list', { name: '等待处理的消息' })
    Object.defineProperties(queue, {
      scrollHeight: { configurable: true, value: 240 },
      clientHeight: { configurable: true, value: 120 },
    })
    queue.scrollTop = 24

    rerender(
      <ThreadWidgetStack
        working
        queuedMessages={[
          firstMessage,
          {
            idempotencyKey: 'input-2',
            role: 'user',
            text: '最新消息',
            sequence: '2',
          },
        ]}
      />,
    )

    expect(queue.scrollTop).toBe(240)
  })

  it('does not change the scroll position when the queue does not overflow', () => {
    const firstMessage = {
      idempotencyKey: 'input-1',
      role: 'user' as const,
      text: '第一条消息',
      sequence: '1',
    }
    const { rerender } = render(
      <ThreadWidgetStack working queuedMessages={[firstMessage]} />,
    )
    const queue = screen.getByRole('list', { name: '等待处理的消息' })
    Object.defineProperties(queue, {
      scrollHeight: { configurable: true, value: 100 },
      clientHeight: { configurable: true, value: 120 },
    })
    queue.scrollTop = 12

    rerender(
      <ThreadWidgetStack
        working
        queuedMessages={[
          firstMessage,
          {
            idempotencyKey: 'input-2',
            role: 'user',
            text: '最新消息',
            sequence: '2',
          },
        ]}
      />,
    )

    expect(queue.scrollTop).toBe(12)
  })

  it('renders localized status text when working with workingLabel', () => {
    // 测试意图：当线程处于等待异步结果/运行中等 busy 状态时，若 working=true，ThreadWidgetStack 必须优先展示格式化后的本地化文案。
    const waitingLabel = formatThreadStatusLabel('WAITING')
    const { rerender } = render(
      <ThreadWidgetStack
        working
        workingLabel={waitingLabel}
        queuedMessages={[]}
      />,
    )
    expect(screen.getByText('等待异步结果')).toBeInTheDocument()

    const runningLabel = formatThreadStatusLabel('RUNNING')
    rerender(
      <ThreadWidgetStack
        working
        workingLabel={runningLabel}
        queuedMessages={[]}
      />,
    )
    expect(screen.getByText('运行中')).toBeInTheDocument()
  })

  it('keeps stack empty when not working even if workingLabel is provided', () => {
    // 测试意图：即使传入了 workingLabel，如果 working=false 且无队列消息，组件仍应处于空闲隐藏状态，不展示工作条。
    const label = formatThreadStatusLabel('WAITING')
    const { container } = render(
      <ThreadWidgetStack
        working={false}
        workingLabel={label}
        queuedMessages={[]}
      />,
    )
    expect(container).toBeEmptyDOMElement()
    expect(screen.queryByText('等待异步结果')).not.toBeInTheDocument()
  })

  it('renders resource-only and mixed supplementary requirements in projection order', async () => {
    const resource = { type: 'resource', fileToken: '00000000-0000-0000-0000-000000000001', name: 'asset.png', mediaType: 'image/png' }
    const contents = [[resource], [{ type: 'text', text: 'before' }, resource, { type: 'text', text: 'after' }]]
    const messages = extractQueuedCustomMessages(contents.map((parts, index) => ({
      threadId: '21', sequence: String(index + 1), type: 'CUSTOM_MESSAGE', state: 'QUEUED',
      idempotencyKey: `custom-${index}`, cancelledAt: null, createdAt: 1,
      payload: { message: { role: 'USER', contents: parts } },
    })))
    render(
      <ResourceBlobUrlContext.Provider value={async () => ({ original: 'blob:asset', preview: 'blob:preview', mediaType: 'image/png' })}>
        <ThreadWidgetStack working={false} queuedCustomMessages={messages} />
      </ResourceBlobUrlContext.Provider>,
    )
    await waitFor(() => expect(screen.getAllByRole('img', { name: 'asset.png' })).toHaveLength(2))
    const list = screen.getByRole('list', { name: '待处理补充要求' })
    const rows = list.querySelectorAll('.thread-input-queue-content')
    expect(Array.from(rows, row => Array.from(row.children, part => part.querySelector('img')?.alt ?? part.textContent)))
      .toEqual([['asset.png'], ['before', 'asset.png', 'after']])
  })

  it('展示只读待处理补充要求，支持中英 i18n 且无任何写/删重排操作入口', () => {
    // 测试意图：QUEUED CUSTOM_MESSAGE 派生的补充要求按只读呈现，展示真实文本并带有稳定 sequence，无删除重排等写交互。
    const customMessages: QueuedCustomMessage[] = [
      {
        id: 'cmd-custom-1',
        sequence: '5',
        text: '请优先补充单元测试',
        contents: [{ type: 'text', text: '请优先补充单元测试' }],
      },
    ]

    const { rerender } = render(
      <ThreadWidgetStack
        working
        queuedMessages={[]}
        queuedCustomMessages={customMessages}
      />,
    )

    expect(screen.getByText('待处理补充要求')).toBeInTheDocument()
    expect(screen.getByText('请优先补充单元测试')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /delete|remove|cancel|删除|取消/i })).not.toBeInTheDocument()

    // 验证稳定 sequence 属性
    const item = screen.getByText('请优先补充单元测试').closest('li')
    expect(item).toHaveAttribute('data-sequence', '5')

    // 验证中英切换
    act(() => setLocale('en-US'))
    expect(screen.getByText('Pending supplementary requirement')).toBeInTheDocument()
    expect(screen.getByText('请优先补充单元测试')).toBeInTheDocument()
    act(() => setLocale('zh-CN'))

    // 模拟应用后快照不再包含 QUEUED CUSTOM_MESSAGE
    rerender(
      <ThreadWidgetStack
        working
        queuedMessages={[]}
        queuedCustomMessages={[]}
      />,
    )
    expect(screen.queryByText('待处理补充要求')).not.toBeInTheDocument()
    expect(screen.queryByText('请优先补充单元测试')).not.toBeInTheDocument()
  })
})
