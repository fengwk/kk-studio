import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, waitFor } from '@testing-library/react'
import type { ReactNode } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { InteractionDTO, InteractionPageDTO } from '@/shared/api/generated/contracts'
import { interactionService } from '@/shared/api/interaction-service'
import { ApplicationEventProvider } from '@/platform/app-events'
import type { ToolDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { ToolMessageBlock } from '@/features/thread/runtime/thread-panel/messages/ToolMessageBlock'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { InteractionCardBody } from './InteractionCardBody'
import { RootInteractionsProvider } from './root-interactions'

const review = {
  path: '/src/Hidden.tsx',
  diff: '-old\n+new',
  sha256: '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
}

/** 待审批 edit：同一调用既有冻结审查，也需要和审批卡去重。 */
function pendingEdit(invocationId: string): ToolDialogueMessage {
  return {
    id: `call-${invocationId}`,
    role: 'tool',
    phase: 'call',
    subjectEntryId: 'asst-hidden',
    toolCallId: `call-${invocationId}`,
    toolName: 'edit',
    rendererKey: 'edit',
    arguments: JSON.stringify({ path: '/src/Hidden.tsx' }),
    contents: [],
    createdAt: 1790467200000,
    status: 'done',
    invocationId,
    invocationStatus: 'WAITING_APPROVAL',
    approval: {
      required: true,
      decision: null,
      decisionId: null,
      reason: null,
      editReview: review,
    },
    editReview: review,
  }
}

function approvalInteraction(invocationId: string): InteractionDTO {
  return {
    type: 'APPROVAL',
    toolInvocationId: invocationId,
    threadId: 'thread-root',
    rootThreadId: 'thread-root',
    sessionId: 'sess-root',
    spaceId: 'space-1',
    toolCallId: `call-${invocationId}`,
    toolName: 'edit',
    argumentsJson: JSON.stringify({ path: '/src/Hidden.tsx' }),
    approval: { required: true, editReview: review },
    queuedSameFileCount: 0,
    createdAt: 1790467200000,
  }
}

describe('执行根 pane 的审批卡审查位', () => {
  let queryClient: QueryClient
  let sockets: FakeApplicationEventChannelHarness

  const wrapper = ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        {children}
      </ApplicationEventProvider>
    </QueryClientProvider>
  )

  beforeEach(() => {
    sockets = new FakeApplicationEventChannelHarness()
    queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    vi.restoreAllMocks()
  })

  function page(items: InteractionDTO[]): InteractionPageDTO {
    return { items, nextCursor: null, total: items.length, freshnessAt: null }
  }

  it('审批存在但审批卡未渲染时工具卡显示差异，卡片挂载后让出、卸载后恢复', async () => {
    const item = approvalInteraction('inv-visible')
    vi.spyOn(interactionService, 'listInteractions').mockResolvedValue(page([item]))

    const view = (cardRendered: boolean) => (
      <RootInteractionsProvider rootThreadId="thread-root">
        <ToolMessageBlock message={pendingEdit('inv-visible')} />
        {cardRendered ? <InteractionCardBody item={item} /> : null}
      </RootInteractionsProvider>
    )

    const { container, rerender } = render(view(false), { wrapper })
    const toolCardDiff = () => container.querySelector('.thread-block-tool .thread-tool-preview-body.is-edit')
    await waitFor(() => expect(interactionService.listInteractions).toHaveBeenCalled())
    // 交互列表里已有该审批，但审批卡未挂载：diff 只能由工具卡展示。
    expect(container.querySelector('.interaction-approval-card')).toBeNull()
    expect(toolCardDiff()).toBeInTheDocument()

    rerender(view(true))
    expect(container.querySelector('.interaction-approval-card')).toBeInTheDocument()
    await waitFor(() => expect(toolCardDiff()).toBeNull())

    rerender(view(false))
    expect(container.querySelector('.interaction-approval-card')).toBeNull()
    expect(toolCardDiff()).toBeInTheDocument()
  })

  it('分页未加载到的审批调用不在审查位内，工具卡保留 diff', async () => {
    // 首页只返回另一条调用：本调用的审批卡尚未加载，工具卡必须继续展示 diff。
    vi.spyOn(interactionService, 'listInteractions')
      .mockResolvedValue(page([approvalInteraction('inv-other')]))

    render(
      <RootInteractionsProvider rootThreadId="thread-root">
        <ToolMessageBlock message={pendingEdit('inv-unloaded')} />
      </RootInteractionsProvider>,
      { wrapper },
    )

    expect(document.querySelector('.thread-tool-preview-body.is-edit')).toBeInTheDocument()
  })
})
