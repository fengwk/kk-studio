import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { beforeEach, expect, it, vi } from 'vitest'
import { InteractionCardBody } from './InteractionCardBody'
import { interactionDraftStore } from './interaction-draft-store'
import {
  LONG_ANSWER,
  LONG_OPTION_COUNT,
  LONG_QUESTION_COUNT,
  LONG_QUESTIONNAIRE,
  LONG_QUESTIONNAIRE_JSON,
} from '@/test-support/resources/long-questionnaire'
import type { InteractionDTO } from '@/shared/api/generated/contracts'
import { interactionService } from '@/shared/api/interaction-service'
import { harnessService } from '@/shared/api/harness-service'
import { ApplicationEventTestProvider } from '@/test-support/application-event-test-provider'

beforeEach(() => {
  interactionDraftStore.resetForTesting()
  vi.restoreAllMocks()
})

it('renders environment waits read-only without approval or questionnaire actions', () => {
  const submit = vi.spyOn(interactionService, 'submitToolInput')
  const approve = vi.spyOn(harnessService, 'decideApproval')
  const item: InteractionDTO = {
    type: 'ENVIRONMENT_WAIT', rootThreadId: 'root', environmentId: 'env',
    environmentName: 'archlinux', waitingCount: 2, createdAt: 1780000000000,
    source: { kind: 'WORKSPACE', id: 'space-1', title: 'Workspace', link: '/workspaces/space-1' },
  }
  render(<InteractionCardBody item={item} />)
  // 环境等待只有聚合身份：展示等待的环境与调用数，不出现任何可操作入口。
  expect(screen.getByRole('status')).toHaveTextContent('2 个工具调用等待 archlinux 上线')
  expect(screen.queryAllByRole('button')).toHaveLength(0)
  expect(submit).not.toHaveBeenCalled()
  expect(approve).not.toHaveBeenCalled()
})

it('renders and submits a long questionnaire without truncating questions, options or answers', async () => {
  const submit = vi.spyOn(interactionService, 'submitToolInput').mockResolvedValue({
    threadId: 'th-1', toolInvocationId: 'int-long', submissionId: 'sub-long',
    actor: 'local-user', acceptedAt: 1790467200000, materialized: false,
  })
  vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue({
    activeTurnId: 'turn-th-1',
  } as never)
  const item: InteractionDTO = {
    type: 'INPUT', rootThreadId: 'root',
    toolInvocationId: 'int-long', threadId: 'th-1', sessionId: 's-1',
    toolCallId: 'call-1', toolName: 'ask_user',
    argumentsJson: LONG_QUESTIONNAIRE_JSON,
    createdAt: 1780000000000,
    source: { kind: 'WORKSPACE', id: 'space-1', title: 'Workspace', link: '/workspaces/space-1' },
  }
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(
    <ApplicationEventTestProvider>
      <QueryClientProvider client={queryClient}>
        <InteractionCardBody item={item} />
      </QueryClientProvider>
    </ApplicationEventTestProvider>,
  )

  // 长问卷的题数与文本完整渲染：每题一个自定义输入，问题原文逐字保留。
  const longQuestion = LONG_QUESTIONNAIRE.questions[0].question
  const inputs = screen.getAllByPlaceholderText('输入自定义回答')
  expect(screen.getAllByText(longQuestion)).toHaveLength(LONG_QUESTION_COUNT)
  expect(inputs).toHaveLength(LONG_QUESTION_COUNT)
  const options = LONG_QUESTIONNAIRE.questions[0].options
  expect(screen.getAllByText(options[LONG_OPTION_COUNT - 1].label)).toHaveLength(LONG_QUESTION_COUNT)
  expect(screen.getAllByText(options[0].description)).toHaveLength(LONG_QUESTION_COUNT * LONG_OPTION_COUNT)

  // 每题仍派发真实 change 事件，批量提交渲染，避免每次输入都重复遍历整张长问卷。
  act(() => {
    for (const input of inputs) {
      fireEvent.change(input, { target: { value: LONG_ANSWER } })
    }
  })
  for (const input of inputs) {
    expect(input).toHaveValue(LONG_ANSWER)
  }

  // 先定位提交按钮，再校验其可访问名称，避免为全部长文本选项计算可访问树。
  const submitBtn = screen.getByText('提交回答', { selector: 'button' })
  expect(submitBtn).toHaveAccessibleName('提交回答')
  expect(submitBtn).not.toBeDisabled()
  fireEvent.click(submitBtn)

  await waitFor(() => {
    expect(submit).toHaveBeenCalledTimes(1)
  })
  // 路径定位目标调用；长答案原样提交、不截断、不静默降级。
  const [threadId, toolInvocationId, body] = submit.mock.calls[0]!
  expect(threadId).toBe('th-1')
  expect(toolInvocationId).toBe('int-long')
  expect(body).toMatchObject({
    type: 'ANSWER', questionId: 'int-long', turnId: 'turn-th-1',
  })
  const answers = body.type === 'ANSWER' ? body.answers : []
  expect(answers).toHaveLength(LONG_QUESTION_COUNT)
  expect(answers).toEqual(Array.from({ length: LONG_QUESTION_COUNT }, () => [LONG_ANSWER]))
})
