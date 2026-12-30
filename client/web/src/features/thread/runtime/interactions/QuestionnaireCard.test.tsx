import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { QueryClient, QueryClientProvider, useQuery } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import type { ReactNode } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '@/shared/api/client'
import { harnessService } from '@/shared/api/harness-service'
import { interactionService } from '@/shared/api/interaction-service'
import { queryKeys } from '@/shared/lib/query-keys'
import { createUuid } from '@/shared/lib/uuid'
import type { InteractionDTO, InteractionPageDTO } from '@/shared/api/generated/contracts'
import { ApplicationEventTestProvider } from '@/test-support/application-event-test-provider'
import { InteractionCardBody } from './InteractionCardBody'
import { QuestionnaireCard } from './QuestionnaireCard'
import { interactionDraftStore } from './interaction-draft-store'
import { toggleSingleOrMultiOption } from './questionnaire-submission'

const SINGLE_ARGUMENTS = JSON.stringify({
  questions: [
    {
      question: '选择迁移窗口',
      options: [
        { label: '本周六凌晨' },
        { label: '本周日凌晨', description: '回滚窗口更长' },
        { label: '下个版本发布后' },
      ],
    },
  ],
})

const MULTI_ARGUMENTS = JSON.stringify({
  questions: [
    {
      question: '选择需要归档的产物',
      multiple: true,
      options: [{ label: '构建日志' }, { label: '测试报告' }, { label: '截图' }],
    },
  ],
})

function ActiveInteractionList({ read }: { read: () => Promise<InteractionPageDTO> }) {
  useQuery({ queryKey: queryKeys.interactions.list('thread-1', null, 50), queryFn: read })
  return null
}

const TWO_QUESTION_ARGUMENTS = JSON.stringify({
  questions: [
    {
      question: '选择迁移窗口',
      options: [{ label: '本周六凌晨' }],
    },
    {
      question: '选择需要归档的产物',
      multiple: true,
      options: [{ label: '构建日志' }],
    },
  ],
})

describe('QuestionnaireCard 选项语义与只读状态', () => {
  let queryClient: QueryClient
  /** 草稿按事项保存在页面内存中，每个测试使用自己的事项。 */
  let interactionId: string

  const wrapper = ({ children }: { children: ReactNode }) => (
    <ApplicationEventTestProvider>
      <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
    </ApplicationEventTestProvider>
  )

  const renderCard = (props: {
    argumentsJson: string
    result?: unknown
  }) =>
    render(
      <QuestionnaireCard
        interactionId={interactionId}
        threadId="thread-1"
        argumentsJson={props.argumentsJson}
        result={props.result}
      />,
      { wrapper },
    )

  beforeEach(() => {
    interactionId = createUuid()
    queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    vi.restoreAllMocks()
    vi.spyOn(harnessService, 'getThreadSnapshot').mockImplementation(async (threadId) => ({
      activeControlId: `turn-${threadId}`,
    } as never))
  })

  it('纯渲染不创建草稿', () => {
    renderCard({ argumentsJson: SINGLE_ARGUMENTS })
    expect(interactionDraftStore.getDraft(interactionId)).toBeUndefined()
  })

  it('跨面板共享输入，首交只发布一次，重挂后精确重试，修改后新交', async () => {
    const submit = vi.spyOn(interactionService, 'submitToolInput').mockRejectedValue(new Error('offline'))
    const first = renderCard({ argumentsJson: SINGLE_ARGUMENTS })
    const second = renderCard({ argumentsJson: SINGLE_ARGUMENTS })
    fireEvent.change(screen.getAllByRole('textbox')[0], { target: { value: 'A' } })
    expect(screen.getAllByRole('textbox')[1]).toHaveValue('A')
    const notify = vi.fn()
    const unsubscribe = interactionDraftStore.subscribe(notify)
    const buttons = screen.getAllByRole('button', { name: '提交回答' })
    act(() => { buttons[1].click(); buttons[0].click() })
    unsubscribe()
    await screen.findAllByText('offline')
    expect(submit).toHaveBeenCalledOnce()
    expect(notify).toHaveBeenCalledTimes(1)
    first.unmount()
    second.unmount()
    renderCard({ argumentsJson: SINGLE_ARGUMENTS })
    fireEvent.click(screen.getByRole('button', { name: '重试' }))
    await waitFor(() => expect(submit).toHaveBeenCalledTimes(2))
    expect(submit.mock.calls[1]).toEqual(submit.mock.calls[0])
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'B' } })
    fireEvent.click(screen.getByRole('button', { name: '提交回答' }))
    await waitFor(() => expect(submit).toHaveBeenCalledTimes(3))
    expect(submit.mock.calls[2][2]).toMatchObject({ answers: [['B']] })
    expect(submit.mock.calls[2][2].submissionId).not.toBe(submit.mock.calls[0][2].submissionId)
  })

  it('读取 control 期间清空草稿不发送旧决定', async () => {
    const submit = vi.spyOn(interactionService, 'submitToolInput').mockRejectedValue(new Error('offline'))
    renderCard({ argumentsJson: SINGLE_ARGUMENTS })
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: '拒绝回答' }))
      interactionDraftStore.clear()
    })
    expect(harnessService.getThreadSnapshot).toHaveBeenCalled()
    expect(submit).not.toHaveBeenCalled()
  })

  it('409 后手动回读确认已解决，清除仍挂载的草稿', async () => {
    vi.spyOn(interactionService, 'submitToolInput').mockRejectedValue(new ApiError('conflict', 409))
    const onSuccess = vi.fn()
    render(<QuestionnaireCard interactionId={interactionId} threadId="thread-1"
      argumentsJson={SINGLE_ARGUMENTS} onSuccess={onSuccess} />, { wrapper })
    fireEvent.click(screen.getAllByRole('radio')[0])
    fireEvent.click(screen.getByRole('button', { name: '提交回答' }))
    const reload = await screen.findByRole('button', { name: '重新载入' })
    render(<ActiveInteractionList read={async () => ({ items: [], nextCursor: null })} />, { wrapper })
    fireEvent.click(reload)
    await waitFor(() => expect(onSuccess).toHaveBeenCalledOnce())
    expect(interactionDraftStore.getDraft(interactionId)).toBeUndefined()
  })

  it.each(['PENDING', 'ACCEPTED'] as const)('Local 投递后刷新失败不可重提 (%s)', async (status) => {
    vi.spyOn(queryClient, 'invalidateQueries').mockRejectedValue(new Error('offline'))
    vi.spyOn(interactionService, 'submitLocalQuestion').mockImplementation(async (_, __, body) => ({
      requestId: body.requestId, questionId: body.questionId, status, resultCode: null,
    }))
    render(<QuestionnaireCard interactionId={interactionId} threadId="thread-1"
      argumentsJson={JSON.stringify({ questions: [{ id: 'choice', question: 'Pick', allowOther: true }] })}
      localQuestion={{ runId: 'run', questionId: 'q', answerStatus: 'UNANSWERED', answerRequestId: null }} />,
    { wrapper })
    await userEvent.click(screen.getByRole('button', { name: '拒绝回答' }))
    expect(screen.queryAllByRole('button', { name: '重试' })).toHaveLength(0)
    expect(screen.getByRole('button', { name: '拒绝回答' })).toBeDisabled()
    expect(screen.getByRole('button', { name: '重新载入' })).toBeEnabled()
  })

  it('投影拒绝后允许新交，旧请求的迟到回执不能解锁新交', async () => {
    let release!: () => void
    const pending = new Promise<void>((resolve) => { release = resolve })
    const submit = vi.spyOn(interactionService, 'submitLocalQuestion')
      .mockImplementationOnce(async (_, __, body) => {
        await pending
        return { questionId: body.questionId, requestId: body.requestId, status: 'REJECTED' }
      })
      .mockImplementationOnce(() => new Promise(() => {}))
    const card = (answerRequestId: string | null) => (
      <QuestionnaireCard
        interactionId={interactionId}
        threadId="thread-1"
        argumentsJson={JSON.stringify({ questions: [{ id: 'choice', question: 'Pick', allowOther: true }] })}
        localQuestion={{
          runId: 'run', questionId: 'q', answerStatus: answerRequestId ? 'REJECTED' : 'UNANSWERED', answerRequestId,
        }}
      />
    )
    const { rerender } = render(card(null), { wrapper })
    const decline = screen.getByRole('button', { name: '拒绝回答' })
    fireEvent.click(decline)
    const firstId = submit.mock.calls[0][2].requestId
    rerender(card(firstId))
    expect(decline).toBeEnabled()
    fireEvent.click(decline)
    expect(submit.mock.calls[1][2].requestId).not.toBe(firstId)
    await act(async () => release())
    expect(decline).toBeDisabled()
  })

  it.each(['reload', 'projection'] as const)('unlocks a Local 409 only after a fresh editable projection (%s)', async (recovery) => {
    let item: Extract<InteractionDTO, { type: 'LOCAL_QUESTION' }> = {
      type: 'LOCAL_QUESTION', interactionId, threadId: 'thread-1', rootThreadId: 'thread-1',
      sessionId: 'session-1', spaceId: 'space-1', controlId: '101', runId: 'run', questionId: 'q',
      argumentsJson: JSON.stringify({ questions: [{ id: 'choice', question: 'Pick', options: [{ label: 'Yes' }] }] }),
      answerStatus: 'REJECTED', answerRequestId: 'previous-answer', createdAt: 1,
    }
    const listKey = queryKeys.interactions.list('thread-1', null, 50)
    const read = vi.fn<() => Promise<InteractionPageDTO>>(async () => ({ items: [item], nextCursor: null }))
    const submit = vi.spyOn(interactionService, 'submitLocalQuestion')
      .mockRejectedValueOnce(new ApiError('conflict', 409))
      .mockImplementationOnce(() => new Promise(() => {}))
    function LocalCard() {
      const { data } = useQuery({ queryKey: listKey, queryFn: read })
      return data?.items[0] ? <InteractionCardBody item={data.items[0]} /> : null
    }
    render(<LocalCard />, { wrapper })
    const choice = await screen.findByRole('radio', { name: 'Yes' })
    fireEvent.click(choice)
    read.mockRejectedValueOnce(new Error('offline'))
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: '提交回答' })) })
    expect(choice).toBeDisabled()

    if (recovery === 'projection') {
      item = { ...item, answerStatus: 'PENDING', answerRequestId: 'other-answer' }
      await act(async () => { fireEvent.click(screen.getByRole('button', { name: '重新载入' })) })
      expect(choice).toBeDisabled()
      await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('回答正在投递'))
      item = { ...item, answerStatus: 'REJECTED' }
      await act(async () => { queryClient.setQueryData(listKey, { items: [item], nextCursor: null }) })
    } else {
      // A reread may confirm the same rejected state that was already displayed before the conflict.
      await act(async () => { fireEvent.click(screen.getByRole('button', { name: '重新载入' })) })
    }
    await waitFor(() => expect(choice).toBeEnabled())
    expect(choice).toBeChecked()
    fireEvent.click(screen.getByRole('button', { name: '提交回答' }))
    expect(submit).toHaveBeenCalledTimes(2)
    expect(submit.mock.calls[1][2].requestId).not.toBe(submit.mock.calls[0][2].requestId)
    expect(submit.mock.calls[1][2].answer).toEqual(submit.mock.calls[0][2].answer)
  })

  it.each(['PENDING', 'ACCEPTED'] as const)('submits Local answers and refreshes the pending list for a %s receipt', async (status) => {
    const invalidate = vi.spyOn(queryClient, 'invalidateQueries')
    const submit = vi.spyOn(interactionService, 'submitLocalQuestion').mockImplementation(
      async (_threadId, _controlId, body) => ({
        requestId: body.requestId,
        questionId: body.questionId,
        status,
        resultCode: null,
      }),
    )
    const onSuccess = vi.fn()
    const user = userEvent.setup()
    render(
      <QuestionnaireCard
        interactionId={interactionId}
        threadId="thread-1"
        localQuestion={{
          runId: 'local-turn',
          questionId: 'native-question',
          answerStatus: 'UNANSWERED',
          answerRequestId: null,
        }}
        onSuccess={onSuccess}
        argumentsJson={JSON.stringify({ questions: [
          { id: 'native-choice', question: 'Pick one', options: [{ label: 'Yes' }], allowOther: false },
          { id: 'native-text', question: 'Explain', options: [{ label: 'Context' }], allowOther: true },
        ] })}
      />,
      { wrapper },
    )
    expect(screen.getAllByRole('textbox')).toHaveLength(1)
    await user.click(screen.getByRole('radio', { name: 'Yes' }))
    await user.type(screen.getByRole('textbox', { name: 'Explain' }), 'Context')
    await user.click(screen.getByRole('button', { name: '提交回答' }))
    await waitFor(() => expect(submit).toHaveBeenCalledWith('thread-1', 'local-turn', {
      questionId: 'native-question',
      requestId: expect.stringMatching(/^[0-9a-f-]{36}$/u),
      answer: { kind: 'answered', answers: {
        'native-choice': { selected: ['Yes'] },
        'native-text': { text: 'Context' },
      } },
    }))
    // A receipt (even ACCEPTED) is not a pending card state; the refreshed projection owns removal.
    await waitFor(() => expect(invalidate).toHaveBeenCalledWith({ queryKey: queryKeys.interactions.all }))
    expect(onSuccess).not.toHaveBeenCalled()
  })

  it.each([
    ['PENDING', '回答正在投递。'],
    ['UNKNOWN', '回答结果未知，请先核对状态再进行后续操作。'],
  ] as const)('Local %s is read-only and cannot submit or decline', async (answerStatus, statusText) => {
    const submit = vi.spyOn(interactionService, 'submitLocalQuestion')
    render(
      <QuestionnaireCard
        interactionId={interactionId}
        threadId="thread-1"
        argumentsJson={JSON.stringify({ questions: [{
          id: 'native-choice',
          question: '选择迁移窗口',
          options: [{ label: '本周日凌晨' }],
          allowOther: false,
        }] })}
        localQuestion={{
          runId: 'local-turn',
          questionId: 'native-question',
          answerStatus,
          answerRequestId: 'attempt-1',
        }}
      />,
      { wrapper },
    )

    expect(screen.getByRole('status')).toHaveTextContent(statusText)
    expect(screen.getAllByRole('radio').every((radio) => (radio as HTMLButtonElement).disabled)).toBe(true)
    expect(screen.queryByRole('button', { name: '提交回答' })).toBeNull()
    expect(screen.queryByRole('button', { name: '拒绝回答' })).toBeNull()
    expect(screen.getByRole('button', { name: '重新载入' })).toBeInTheDocument()
    expect(submit).not.toHaveBeenCalled()
  })

  it('a lost Local admission response is confirmed with the same request ID and answer', async () => {
    const requestIds: string[] = []
    const answers: unknown[] = []
    const submit = vi.spyOn(interactionService, 'submitLocalQuestion').mockImplementation(
      async (_threadId, _controlId, body) => {
        requestIds.push(body.requestId)
        answers.push(body.answer)
        if (requestIds.length === 1) throw new Error('Connection reset')
        return {
          requestId: body.requestId,
          questionId: body.questionId,
          status: 'PENDING',
          resultCode: null,
        }
      },
    )
    const user = userEvent.setup()
    render(
      <QuestionnaireCard
        interactionId={interactionId}
        threadId="thread-1"
        argumentsJson={JSON.stringify({ questions: [{
          id: 'native-choice',
          question: '选择迁移窗口',
          options: [{ label: '本周日凌晨' }],
          allowOther: false,
        }] })}
        localQuestion={{
          runId: 'local-turn',
          questionId: 'native-question',
          answerStatus: 'UNANSWERED',
          answerRequestId: null,
        }}
      />,
      { wrapper },
    )

    await user.click(screen.getByRole('radio', { name: '本周日凌晨' }))
    await user.click(screen.getByRole('button', { name: '提交回答' }))
    await screen.findByText('Connection reset')
    // Until the same request is confirmed, the answer and decline affordances cannot mint a new ID.
    expect(screen.getByRole('button', { name: '拒绝回答' })).toBeDisabled()
    expect(screen.queryByRole('button', { name: '提交回答' })).toBeNull()
    await user.click(screen.getByRole('button', { name: '重试' }))

    await waitFor(() => expect(submit).toHaveBeenCalledTimes(2))
    expect(requestIds[1]).toBe(requestIds[0])
    expect(answers[1]).toEqual(answers[0])
  })

  it('REJECTED permits a fresh request ID while keeping the existing answer draft', async () => {
    const submit = vi.spyOn(interactionService, 'submitLocalQuestion').mockImplementation(
      async (_threadId, _controlId, body) => ({
        requestId: body.requestId,
        questionId: body.questionId,
        status: 'REJECTED',
        resultCode: null,
      }),
    )
    const user = userEvent.setup()
    render(
      <QuestionnaireCard
        interactionId={interactionId}
        threadId="thread-1"
        argumentsJson={JSON.stringify({ questions: [{
          id: 'native-choice',
          question: '选择迁移窗口',
          options: [{ label: '本周日凌晨' }],
          allowOther: false,
        }] })}
        localQuestion={{
          runId: 'local-turn',
          questionId: 'native-question',
          answerStatus: 'REJECTED',
          answerRequestId: 'previous-request',
        }}
      />,
      { wrapper },
    )
    await user.click(screen.getByRole('radio', { name: '本周日凌晨' }))
    await user.click(screen.getByRole('button', { name: '提交回答' }))

    await waitFor(() => expect(submit).toHaveBeenCalledTimes(1))
    const firstBody = submit.mock.calls[0][2]
    expect(firstBody.requestId).not.toBe('previous-request')
    expect(firstBody.requestId).toMatch(/^[0-9a-f-]{36}$/u)
    expect(firstBody.answer).toEqual({
      kind: 'answered',
      answers: { 'native-choice': { selected: ['本周日凌晨'] } },
    })
  })

  it('单选选项是单选组里唯一 Tab 停靠点，方向键移动焦点，空格与回车完成选择', async () => {
    const user = userEvent.setup()
    renderCard({ argumentsJson: SINGLE_ARGUMENTS })

    // 题目文本是单选组的可访问名称，选项以 radio + aria-checked 暴露状态。
    const group = screen.getByRole('radiogroup', { name: '选择迁移窗口' })
    const radios = screen.getAllByRole('radio')
    expect(radios).toHaveLength(3)
    expect(group).toContainElement(radios[0])
    expect(radios.map((radio) => radio.getAttribute('aria-checked'))).toEqual([
      'false',
      'false',
      'false',
    ])
    // 组内只有一个选项可由 Tab 进入。
    expect(radios.map((radio) => radio.getAttribute('tabindex'))).toEqual([
      '0',
      '-1',
      '-1',
    ])

    await user.tab()
    expect(radios[0]).toHaveFocus()

    // 方向键只在组内移动焦点，不改变选择。
    await user.keyboard('{ArrowDown}')
    expect(radios[1]).toHaveFocus()
    expect(radios[0]).toHaveAttribute('aria-checked', 'false')
    // 停靠点跟随最近聚焦的选项，Tab 离开再回来不会跳回第一项。
    expect(radios.map((radio) => radio.getAttribute('tabindex'))).toEqual([
      '-1',
      '0',
      '-1',
    ])

    await user.keyboard('[Space]')
    expect(radios[1]).toHaveAttribute('aria-checked', 'true')
    expect(radios[0]).toHaveAttribute('aria-checked', 'false')

    await user.keyboard('{ArrowDown}')
    expect(radios[2]).toHaveFocus()
    await user.keyboard('{Enter}')
    expect(radios[2]).toHaveAttribute('aria-checked', 'true')
    expect(radios[1]).toHaveAttribute('aria-checked', 'false')

    // 焦点在第 3 项时继续向下环绕回第 1 项。
    await user.keyboard('{ArrowDown}')
    expect(radios[0]).toHaveFocus()
    expect(radios[0]).toHaveAttribute('aria-checked', 'false')

    // Home/End 直接到组内首尾，选择不变。
    await user.keyboard('{End}')
    expect(radios[2]).toHaveFocus()
    await user.keyboard('{Home}')
    expect(radios[0]).toHaveFocus()
    expect(radios[2]).toHaveAttribute('aria-checked', 'true')
  })

  it('多选选项保持复选框语义，每一项独立切换且都可 Tab 进入', () => {
    renderCard({ argumentsJson: MULTI_ARGUMENTS })

    expect(screen.queryByRole('radiogroup')).toBeNull()
    expect(screen.getByRole('group', { name: '选择需要归档的产物' })).toBeInTheDocument()
    const checkboxes = screen.getAllByRole('checkbox')
    expect(checkboxes).toHaveLength(3)
    expect(checkboxes.map((checkbox) => checkbox.getAttribute('tabindex'))).toEqual([
      null,
      null,
      null,
    ])

    fireEvent.click(checkboxes[0])
    fireEvent.click(checkboxes[2])
    expect(checkboxes.map((checkbox) => checkbox.getAttribute('aria-checked'))).toEqual([
      'true',
      'false',
      'true',
    ])

    fireEvent.click(checkboxes[0])
    expect(checkboxes[0]).toHaveAttribute('aria-checked', 'false')
    expect(checkboxes[2]).toHaveAttribute('aria-checked', 'true')
  })

  it('单选的自定义输入仍清空预置选项，只提交自定义文本', () => {
    renderCard({ argumentsJson: SINGLE_ARGUMENTS })

    const firstRadio = screen.getAllByRole('radio')[0]
    fireEvent.click(firstRadio)
    expect(firstRadio).toHaveAttribute('aria-checked', 'true')

    fireEvent.change(screen.getByPlaceholderText('输入自定义回答'), {
      target: { value: '改为下周三' },
    })
    expect(firstRadio).toHaveAttribute('aria-checked', 'false')
    expect(screen.getByRole('button', { name: '提交回答' })).toBeEnabled()
  })

  it('提交锁定期间保留选中项并禁止继续操作，读屏仍可获知选中状态', async () => {
    // 提交中的冻结状态：请求不回包，卡片保持只读锁。
    vi.spyOn(interactionService, 'submitToolInput').mockImplementation(
      () => new Promise(() => {}),
    )
    renderCard({ argumentsJson: SINGLE_ARGUMENTS })

    fireEvent.click(screen.getAllByRole('radio')[1])
    fireEvent.click(screen.getByRole('button', { name: '提交回答' }))

    const radios = screen.getAllByRole('radio')
    for (const radio of radios) {
      expect(radio).toBeDisabled()
    }
    expect(radios[1]).toHaveAttribute('aria-checked', 'true')
    expect(radios[1]).toHaveClass('is-selected')
  })

  it('只读围栏可 Reload 权威待处理列表并保留问卷草稿', async () => {
    const fencedInput: InteractionDTO = {
      type: 'INPUT', toolInvocationId: interactionId, threadId: 'thread-1', sessionId: 'session-1',
      rootThreadId: 'thread-1', spaceId: 'thread-1', toolCallId: 'call-1', toolName: 'ask',
      argumentsJson: SINGLE_ARGUMENTS, createdAt: 1,
    }
    const read = vi.fn(async () => ({ items: [fencedInput], nextCursor: null }))
    queryClient.setQueryData<InteractionPageDTO>(queryKeys.interactions.list('thread-1', null, 50), {
      items: [fencedInput],
      nextCursor: null,
      })
    interactionDraftStore.updateQuestionDraft(interactionId, 0, () => ({
      selectedLabels: ['本周日凌晨'],
      customText: '',
    }))
    const submission = interactionDraftStore.startSubmission(interactionId, { id: createUuid(), answers: [['本周日凌晨']] })
    interactionDraftStore.finishSubmission(interactionId, submission, 'readonly', 'This item has changed.')
    const user = userEvent.setup()
    render(
      <>
        <ActiveInteractionList read={read} />
        <QuestionnaireCard interactionId={interactionId} threadId="thread-1" argumentsJson={SINGLE_ARGUMENTS} />
      </>,
      { wrapper },
    )
    await waitFor(() => expect(read).toHaveBeenCalled())
    read.mockClear()

    await user.click(screen.getByRole('button', { name: /reload|重新载入/iu }))

    await waitFor(() => expect(read).toHaveBeenCalledOnce())
    expect(await screen.findByText('此事项的最新状态已重新载入，请重新确认后提交。')).toBeInTheDocument()
    const radios = screen.getAllByRole('radio')
    expect(radios[1]).toHaveAttribute('aria-checked', 'true')
    expect(radios[1]).toBeEnabled()
  })

  it('已回答的只读卡片按题展示所选项且不再渲染任何选择控件', () => {
    renderCard({
      argumentsJson: SINGLE_ARGUMENTS,
      result: { declined: false, answers: [['本周日凌晨']] },
    })

    expect(screen.getByText('本周日凌晨')).toBeInTheDocument()
    expect(screen.queryAllByRole('radio')).toHaveLength(0)
    expect(screen.queryAllByRole('checkbox')).toHaveLength(0)
    expect(screen.queryByPlaceholderText('输入自定义回答')).toBeNull()
    expect(screen.queryByRole('button', { name: '提交回答' })).toBeNull()
  })

  it('每道题的自定义输入框以该题题干作为可访问名称', () => {
    renderCard({ argumentsJson: TWO_QUESTION_ARGUMENTS })

    const inputs = screen.getAllByRole('textbox')
    expect(inputs).toHaveLength(2)
    // 题干 id 同时标记选项组与自定义输入框，读屏能播报第几题与该题的题面。
    expect(inputs[0]).toHaveAccessibleName('选择迁移窗口')
    expect(inputs[1]).toHaveAccessibleName('选择需要归档的产物')
    const labelledBy = inputs[0].getAttribute('aria-labelledby')
    expect(labelledBy).not.toBeNull()
    expect(document.getElementById(labelledBy!)).toHaveTextContent('选择迁移窗口')
  })

  it('单选再次点击已选项保持选中', () => {
    renderCard({ argumentsJson: SINGLE_ARGUMENTS })

    const radios = screen.getAllByRole('radio')
    fireEvent.click(radios[1])
    expect(radios[1]).toHaveAttribute('aria-checked', 'true')
    // 单选点击已选项不产生取消：选择只会被新的选项替换。
    fireEvent.click(radios[1])
    expect(radios[1]).toHaveAttribute('aria-checked', 'true')
  })

  it('单选切换函数对同一标签只返回该标签，不存在取消分支', () => {
    expect(
      toggleSingleOrMultiOption(
        { selectedLabels: ['本周六凌晨'], customText: '边输入边修改' },
        '本周六凌晨',
        false,
      ),
    ).toEqual({ selectedLabels: ['本周六凌晨'], customText: '' })
  })

  const localQuestion = { runId: 'run', questionId: 'q', answerStatus: 'UNANSWERED', answerRequestId: null } as const

  it('Local 同 ID 不同选项不能折叠提交', () => {
    const questions = ['A', 'B'].map(label => ({ id: 'same', question: label, options: [{ label }] }))
    render(<QuestionnaireCard interactionId={interactionId} threadId="thread-1"
      argumentsJson={JSON.stringify({ questions })} localQuestion={localQuestion} />, { wrapper })
    expect(screen.queryAllByRole('radio')).toHaveLength(0)
    expect(screen.queryByRole('button', { name: '提交回答' })).toBeNull()
    expect(screen.getByRole('alert')).toHaveTextContent('无法显示这个问题')
    expect(screen.getByRole('button', { name: '拒绝回答' })).toBeEnabled()
  })

  it.each(['offline', 'conflict'])('无效 Local 问卷拒答恢复 %s', async (failure) => {
    const submit = vi.spyOn(interactionService, 'submitLocalQuestion')
      .mockRejectedValueOnce(failure === 'offline' ? new Error('offline') : new ApiError('conflict', 409))
      .mockRejectedValue(new Error('offline'))
    const onSuccess = vi.fn()
    render(<QuestionnaireCard interactionId={interactionId} threadId="thread-1" argumentsJson="{oops"
      localQuestion={localQuestion} onSuccess={onSuccess} />, { wrapper })
    const decline = screen.getByRole('button', { name: '拒绝回答' })
    await act(async () => { fireEvent.click(decline) })
    expect(decline).toBeDisabled()
    expect(submit.mock.calls[0][2].answer).toEqual({ kind: 'declined' })
    if (failure === 'offline') {
      await act(async () => { fireEvent.click(screen.getByRole('button', { name: '重试' })) })
      expect(submit.mock.calls[1]).toEqual(submit.mock.calls[0])
    } else {
      const items: InteractionDTO[] = []
      render(<ActiveInteractionList read={async () => ({ items: [...items], nextCursor: null })} />, { wrapper })
      const reload = screen.getByRole('button', { name: '重新载入' })
      await act(async () => { fireEvent.click(reload) })
      expect(decline).toBeDisabled()
      items.push({
        type: 'LOCAL_QUESTION', interactionId, threadId: 'thread-1', rootThreadId: 'thread-1',
        sessionId: 'session-1', spaceId: 'space-1', controlId: '101', argumentsJson: '{oops', createdAt: 1,
        ...localQuestion,
      })
      fireEvent.click(reload)
      await waitFor(() => expect(decline).toBeEnabled())
      expect(onSuccess).not.toHaveBeenCalled()
      expect(submit).toHaveBeenCalledOnce()
    }
  })

  it('参数无法解析时用告警横幅说明具体原因，原始参数默认收起', () => {
    renderCard({ argumentsJson: '{oops' })

    const alert = screen.getByRole('alert')
    expect(alert).toHaveClass('interaction-error-banner')
    expect(alert).toHaveTextContent('无法显示这个问题')
    expect(alert.querySelector('svg')).not.toBeNull()

    const diagnostics = document.querySelector('details')
    expect(diagnostics).not.toBeNull()
    expect(diagnostics).not.toHaveAttribute('open')
    expect(diagnostics).toHaveTextContent('{oops')
  })

  it('无效问卷仍能用拒答让 Thread 继续，拒答后回读待处理事实', async () => {
    const user = userEvent.setup()
    const submitSpy = vi.spyOn(interactionService, 'submitToolInput').mockResolvedValue({
      threadId: 'thread-1',
      toolInvocationId: interactionId,
      submissionId: 'sub-invalid',
      actorId: '1',
      acceptedAt: 1790467200000,
      materialized: false,
    })
    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries')
    renderCard({ argumentsJson: '{oops' })

    // 无法作答时不能留在死路：拒答是唯一可继续的操作。
    expect(screen.queryByRole('button', { name: '提交回答' })).toBeNull()
    await user.click(screen.getByRole('button', { name: '拒绝回答' }))

    await waitFor(() => expect(submitSpy).toHaveBeenCalledTimes(1))
    expect(submitSpy).toHaveBeenCalledWith('thread-1', interactionId, {
      type: 'DECLINE',
      submissionId: expect.any(String),
      controlId: 'turn-thread-1',
    })
    await waitFor(() =>
      expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: queryKeys.interactions.all }),
    )
  })

  it('拒答失败后再次拒答复用同一 submissionId，不产生第二个决定', async () => {
    const user = userEvent.setup()
    const submissionIds: string[] = []
    const submitSpy = vi.spyOn(interactionService, 'submitToolInput').mockImplementation(
      async (_threadId, _toolInvocationId, body) => {
        submissionIds.push(body.submissionId)
        throw new Error('Connection reset')
      },
    )
    renderCard({ argumentsJson: '{oops' })

    await user.click(screen.getByRole('button', { name: '拒绝回答' }))
    await waitFor(() => expect(submitSpy).toHaveBeenCalledTimes(1))
    // 失败原因留在卡片上，拒答入口仍可重试。
    expect(await screen.findByText('Connection reset')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '拒绝回答' }))
    await waitFor(() => expect(submitSpy).toHaveBeenCalledTimes(2))
    expect(submissionIds[1]).toBe(submissionIds[0])
  })

  it('选项样式使用柔和底色与统一指示器尺寸，不画突兀外框并保留全局焦点轮廓', () => {
    const css = readFileSync(
      resolve(process.cwd(), 'src/features/thread/runtime/interactions/interaction-card-content.css'),
      'utf8',
    )
    const optionRule = css.match(/^\.interaction-option-btn\s*\{[^}]*\}/m)?.[0] ?? ''
    const selectedRule = css.match(/^\.interaction-option-btn\.is-selected\s*\{[^}]*\}/m)?.[0] ?? ''
    const indicatorRule = css.match(/^\.interaction-option-indicator\s*\{[^}]*\}/m)?.[0] ?? ''

    expect(optionRule).toContain('border: 1px solid transparent')
    expect(optionRule).toContain('background: var(--bg)')
    expect(selectedRule).toContain('background: var(--accent-soft)')
    expect(selectedRule).not.toContain('border-color: var(--accent)')
    // 焦点样式沿用全局 :focus-visible 轮廓，不单独覆盖。
    expect(css).not.toMatch(/\.interaction-option-btn:focus-visible\s*\{/)
    expect(indicatorRule).toContain('width: 16px')
    expect(indicatorRule).toContain('height: 16px')
    expect(indicatorRule).toContain('flex: 0 0 16px')
  })
})
