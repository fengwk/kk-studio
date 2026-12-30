import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import type { ReactNode } from 'react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { markThreadSnapshotUnavailable } from '@/features/thread/runtime/state/thread-snapshot-cache'
import { ApiError } from '@/shared/api/client'
import { harnessService } from '@/shared/api/harness-service'
import { bindPageAccount, releasePageAccount } from '@/shared/api/session-expiry'
import { setLocale } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { ApplicationEventTestProvider } from '@/test-support/application-event-test-provider'
import { interactionService } from '@/shared/api/interaction-service'
import type { HarnessThreadSnapshotDTO, InteractionApproval, InteractionLocalApproval } from '@/shared/api/generated/contracts'
import { ApprovalCard } from './ApprovalCard'
import { InteractionCardBody } from './InteractionCardBody'

afterEach(() => {
  vi.restoreAllMocks()
  releasePageAccount()
  setLocale('zh-CN')
})
let queryClient: QueryClient
beforeEach(() => {
  queryClient = new QueryClient()
  vi.spyOn(harnessService, 'getThreadSnapshot').mockResolvedValue({ activeControlId: 'turn-source-child' } as HarnessThreadSnapshotDTO)
})

function wrapper({ children }: { children: ReactNode }) {
  return (
    <ApplicationEventTestProvider>
      <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
    </ApplicationEventTestProvider>
  )
}
const args = '{"command":"pwd\\nls -la","workdir":"/srv/完整目录","timeout":3000}'
const props = { threadId: 'source-child', invocationId: 'original-invocation', toolName: 'shell',
  argumentsJson: args, approval: { required: true, reason: 'Permission rules require approval' } }

it('write 审批默认显示完整待写正文，新文件仍接受 null SHA', () => {
  render(
    <ApprovalCard
      {...props}
      toolName="write"
      argumentsJson={'{"path":"/workspace/new.txt","content":"NEW CONTENT"}'}
      approval={{
        required: true,
        editReview: {
          path: '/canonical/new.txt',
          diff: '+1|NEW CONTENT',
          sha256: null,
        },
      }}
    />,
    { wrapper },
  )

  expect(screen.getByText('/canonical/new.txt')).toBeInTheDocument()
  expect(document.querySelector('.is-added')?.textContent).toBe('+1|NEW CONTENT')
  expect(screen.getByText('NEW CONTENT', { exact: true })).toBeVisible()
  expect(screen.getByRole('button', { name: '允许' })).toBeEnabled()
})

it('write 覆盖审批可切换查看哈希保护的冻结 diff', () => {
  render(
    <ApprovalCard
      {...props}
      toolName="write"
      argumentsJson={'{"path":"/workspace/a.txt","content":"whole replacement"}'}
      approval={{
        required: true,
        editReview: {
          path: '/canonical/a.txt',
          diff: '@@ -1 +1 @@\n-1|before\n+1|after',
          sha256: '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
        },
      }}
    />,
    { wrapper },
  )

  expect(screen.getByText('/canonical/a.txt')).toBeInTheDocument()
  expect(document.querySelector('.is-removed')?.textContent).toBe('-1|before\n')
  expect(document.querySelector('.is-added')?.textContent).toBe('+1|after')
  expect(screen.getByText('whole replacement')).toBeVisible()
  expect(screen.getByText('审查 Diff').closest('details')).not.toHaveAttribute('open')
  expect(document.querySelector('.thread-tool-lossy-warning')).not.toBeInTheDocument()
})

it('write 不把未完成的参数前缀当作待写正文', () => {
  render(
    <ApprovalCard
      {...props}
      toolName="write"
      argumentsJson={'{"path":"/workspace/a.txt","content":"unfrozen prefix'}
      approval={{ required: true, editReview: { path: '/canonical/a.txt', diff: '+1|frozen', sha256: null } }}
    />,
    { wrapper },
  )

  expect(screen.queryByText('unfrozen prefix')).not.toBeInTheDocument()
  expect(screen.getByText('+1|frozen')).toBeVisible()
})

it('write 审批无需打开 diff 就能看到有损解码警示', () => {
  const renderCard = (invalidSequences: number) => (
    <ApprovalCard
      {...props}
      toolName="write"
      argumentsJson={'{"path":"/workspace/a.txt","content":"whole replacement"}'}
      approval={{
        required: true,
        editReview: {
          path: '/canonical/a.txt',
          diff: '@@ -1 +1 @@\n-1|before\n+1|after',
          sha256: '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
          lossyDecode: { encoding: 'GB18030', invalidSequences },
        },
      }}
    />
  )
  const { container, rerender } = render(renderCard(2), { wrapper })

  const warning = container.querySelector('.thread-tool-lossy-warning')
  expect(warning).toHaveTextContent(
    '原文件有 2 处字节序列不是有效的 GB18030，显示为 �；保存后仍保留的这些位置会写为 U+FFFD，原始字节无法恢复。',
  )
  // 默认正文与权限操作均可见时，警示不能藏在折叠的 diff 中。
  expect(warning).toBeVisible()
  expect(warning?.nextElementSibling).toHaveClass('thread-tool-preview-body', 'is-write')
  expect(container.querySelector('.is-removed')?.textContent).toBe('-1|before\n')

  setLocale('en-US')
  rerender(renderCard(1))
  expect(container.querySelector('.thread-tool-lossy-warning')).toHaveTextContent(
    'The original file contains 1 byte sequence that is not valid GB18030, shown as �.'
      + ' If it is still present, it is saved as U+FFFD, so its original bytes cannot be recovered.',
  )
})

it('显示同文件后续审批数量并本地化单复数文案', () => {
  const { rerender } = render(<ApprovalCard {...props} queuedSameFileCount={2} />, { wrapper })
  expect(screen.getByText('处理后，此文件还有 2 个修改将依次请求审批')).toBeInTheDocument()
  setLocale('en-US')
  rerender(<ApprovalCard {...props} queuedSameFileCount={1} />)
  expect(screen.getByText('1 more change to this file will ask for approval after this one'))
    .toBeInTheDocument()
})

it('审批参数逐字段可读；不展示审批原因，拒绝输入有双语标签', () => {
  const { rerender } = render(<ApprovalCard {...props} />, { wrapper })
  expect(screen.queryByText(props.approval.reason)).not.toBeInTheDocument()
  expect(screen.getByText('命令')).toBeInTheDocument()
  expect(document.querySelector('pre.is-command')?.textContent).toBe('pwd\nls -la')
  expect(screen.getByText('/srv/完整目录')).toBeInTheDocument()
  expect(screen.getByText('timeout')).toBeInTheDocument()
  expect(screen.getByText('3000')).toBeInTheDocument()
  expect(screen.queryByText(args)).not.toBeInTheDocument()
  expect(screen.getByRole('textbox', { name: '拒绝原因（可选）' })).toBeInTheDocument()
  expect(screen.getByRole('button', { name: '拒绝' })).toHaveClass('btn-secondary', 'danger', 'is-compact')
  expect(screen.getByRole('button', { name: '允许' })).toHaveClass('btn-primary')
  setLocale('en-US')
  rerender(<ApprovalCard {...props} />)
  expect(screen.getByRole('textbox', { name: 'Reason for denial (optional)' })).toBeInTheDocument()
})

it('拒绝在途禁用；失败精确复用 decisionId，写回原始来源身份', async () => {
  const decide = vi.spyOn(harnessService, 'decideApproval')
    .mockRejectedValueOnce(new Error('network unavailable')).mockResolvedValue({} as never)
  const done = vi.fn()
  render(<ApprovalCard {...props} onSuccess={done} />, { wrapper })
  fireEvent.click(screen.getByRole('button', { name: '拒绝' }))
  expect(screen.getByRole('button', { name: '允许' })).toBeDisabled()
  await screen.findByText('network unavailable')
  fireEvent.click(screen.getByRole('button', { name: '拒绝' }))
  await waitFor(() => expect(done).toHaveBeenCalledTimes(1))
  expect(decide.mock.calls[1]).toEqual(decide.mock.calls[0])
  expect(decide).toHaveBeenLastCalledWith('source-child', 'original-invocation', {
    decision: 'DENY', decisionId: expect.any(String), reason: null, controlId: 'turn-source-child',
  })
})

const childApproval: InteractionApproval = {
  type: 'APPROVAL', toolInvocationId: '31', threadId: '12', rootThreadId: '11', spaceId: '5', sessionId: '21',
  toolCallId: 'list-reports', toolName: 'shell', argumentsJson: '{"command":"pwd"}', approval: { required: true },
  queuedSameFileCount: 0, createdAt: 1,
}

it('未订阅的子线程审批按真实来源读取新 control，不用根线程或旧快照', async () => {
  vi.mocked(harnessService.getThreadSnapshot).mockRestore()
  queryClient.setQueryData(queryKeys.threads.snapshot('11'), { activeControlId: '111' })
  queryClient.setQueryData(queryKeys.threads.snapshot('12'), { activeControlId: '122' })
  const http = vi.spyOn(globalThis, 'fetch')
    .mockResolvedValueOnce(Response.json({ activeControlId: '123' }))
    .mockResolvedValueOnce(Response.json({ id: '31', threadId: '12', status: 'READY' }))
  const done = vi.fn()
  render(<InteractionCardBody item={childApproval} onSuccess={done} />, { wrapper })

  fireEvent.click(screen.getByRole('button', { name: '允许' }))
  await waitFor(() => expect(done).toHaveBeenCalledOnce())
  expect(http.mock.calls.map(([url, options]) => [options?.method, url])).toEqual([
    ['GET', '/api/harness/threads/12'],
    ['PUT', '/api/harness/threads/12/tool-invocations/31/approval'],
  ])
  expect(JSON.parse(String(http.mock.calls[1]?.[1]?.body))).toEqual({
    decision: 'ALLOW', controlId: '123', decisionId: expect.any(String), reason: null,
  })
})

it('来源线程撤权后 GET 返回 404，不回退到可用的旧 control 或发送决定', async () => {
  vi.mocked(harnessService.getThreadSnapshot).mockRestore()
  queryClient.setQueryData(queryKeys.threads.snapshot('12'), { activeControlId: '123' })
  const http = vi.spyOn(globalThis, 'fetch').mockImplementation(async () => Response.json(
    { title: 'Thread not found' },
    { status: 404, headers: { 'Content-Type': 'application/problem+json' } },
  ))
  const done = vi.fn()
  render(<InteractionCardBody item={childApproval} onSuccess={done} />, { wrapper })

  fireEvent.click(screen.getByRole('button', { name: '允许' }))
  expect(await screen.findByText('Thread not found')).toBeVisible()
  expect(http).toHaveBeenCalledExactlyOnceWith('/api/harness/threads/12', expect.objectContaining({ method: 'GET' }))
  expect(done).not.toHaveBeenCalled()
})

it('来源线程在读快照期间撤权时不提交迟到的 control', async () => {
  let complete!: (value: HarnessThreadSnapshotDTO) => void
  const snapshot = vi.mocked(harnessService.getThreadSnapshot).mockImplementationOnce(() => (
    new Promise(resolve => { complete = resolve })
  ))
  queryClient.setQueryData(queryKeys.threads.snapshot('12'), { activeControlId: '122' })
  const decide = vi.spyOn(harnessService, 'decideApproval').mockResolvedValue({} as never)
  render(<InteractionCardBody item={childApproval} />, { wrapper })

  fireEvent.click(screen.getByRole('button', { name: '允许' }))
  expect(snapshot).toHaveBeenCalledExactlyOnceWith('12')
  await act(async () => {
    markThreadSnapshotUnavailable(queryClient, '12')
    complete({ activeControlId: '123' } as HarnessThreadSnapshotDTO)
  })
  expect(decide).not.toHaveBeenCalled()
})

it('同帧同目标的按钮和跨面板 Enter 只提交一次，其他目标不锁，失败后另一个面板可明确重试', async () => {
  let refuse!: (error: Error) => void
  const decide = vi.spyOn(harnessService, 'decideApproval')
    .mockImplementationOnce(() => new Promise((_resolve, reject) => { refuse = reject }))
    .mockResolvedValue({} as never)
  const done = vi.fn()
  render(<>
    <section aria-label="根面板"><ApprovalCard {...props} /></section>
    <section aria-label="状态面板"><ApprovalCard {...props} onSuccess={done} /></section>
    <section aria-label="另一目标"><ApprovalCard {...props} invocationId="different" /></section>
  </>, { wrapper })
  const root = within(screen.getByRole('region', { name: '根面板' }))
  const status = within(screen.getByRole('region', { name: '状态面板' }))
  const other = within(screen.getByRole('region', { name: '另一目标' }))
  const allow = root.getByRole('button', { name: '允许' })
  const rootReason = root.getByRole('textbox')
  const statusReason = status.getByRole('textbox')
  act(() => {
    fireEvent.click(allow)
    fireEvent.keyDown(rootReason, { key: 'Enter' })
    fireEvent.keyDown(statusReason, { key: 'Enter' })
  })
  await waitFor(() => expect(decide).toHaveBeenCalledTimes(1))
  expect(allow).toBeDisabled()
  expect(status.getByRole('button', { name: '拒绝' })).toBeDisabled()
  expect(other.getByRole('button', { name: '允许' })).toBeEnabled()
  await act(async () => { refuse(new Error('network unavailable')) })
  expect(root.getByText('network unavailable')).toBeVisible()
  expect(decide).toHaveBeenCalledTimes(1)
  fireEvent.click(status.getByRole('button', { name: '拒绝' }))
  await waitFor(() => expect(done).toHaveBeenCalledOnce())
  expect(decide).toHaveBeenCalledTimes(2)
  expect(decide.mock.calls[1][2].decision).toBe('DENY')
})

it('账号撤权时丢弃仍在途的成功回执，不刷新旧审批或调用成功回调', async () => {
  bindPageAccount('actor')
  let complete!: () => void
  const decide = vi.spyOn(harnessService, 'decideApproval').mockImplementationOnce(() => new Promise(resolve => {
    complete = () => resolve({} as never)
  }))
  const invalidate = vi.spyOn(QueryClient.prototype, 'invalidateQueries')
  const done = vi.fn()
  render(<ApprovalCard {...props} onSuccess={done} />, { wrapper })
  fireEvent.click(screen.getByRole('button', { name: '允许' }))
  await waitFor(() => expect(decide).toHaveBeenCalledOnce())
  await act(async () => {
    bindPageAccount(null)
    complete()
  })
  expect(invalidate).not.toHaveBeenCalled()
  expect(done).not.toHaveBeenCalled()
})

it('输入拒绝原因后按 Enter 提交该原因；空白原因交由后端默认处理', async () => {
  const decide = vi.spyOn(harnessService, 'decideApproval').mockResolvedValue({} as never)
  const { rerender } = render(<ApprovalCard {...props} />, { wrapper })
  const input = screen.getByRole('textbox', { name: '拒绝原因（可选）' })
  fireEvent.change(input, { target: { value: '不应执行此命令' } })
  await act(async () => {
    fireEvent.keyDown(input, { key: 'Enter', isComposing: true })
    fireEvent.keyDown(input, { key: 'Enter', keyCode: 229 })
  })
  expect(decide).not.toHaveBeenCalled()
  fireEvent.keyDown(input, { key: 'Enter' })
  await waitFor(() => expect(decide).toHaveBeenLastCalledWith('source-child', 'original-invocation', {
    decision: 'DENY', decisionId: expect.any(String), reason: '不应执行此命令', controlId: 'turn-source-child',
  }))

  expect(decide).toHaveBeenCalledOnce()
  decide.mockClear()
  rerender(<ApprovalCard {...props} />)
  fireEvent.change(input, { target: { value: '   ' } })
  fireEvent.click(screen.getByRole('button', { name: '拒绝' }))
  await waitFor(() => expect(decide).toHaveBeenLastCalledWith('source-child', 'original-invocation', {
    decision: 'DENY', decisionId: expect.any(String), reason: null, controlId: 'turn-source-child',
  }))
})

it('409 围栏不可重试且保留参数和拒绝按钮的 danger 语义', async () => {
  vi.spyOn(harnessService, 'decideApproval').mockRejectedValue(new ApiError('stale version', 409))
  render(<ApprovalCard {...props} />, { wrapper })
  fireEvent.click(screen.getByRole('button', { name: '允许' }))
  await waitFor(() => expect(screen.getByRole('button', { name: '拒绝' })).toBeDisabled())
  await waitFor(() => expect(document.querySelector('.is-non-recoverable')).toBeInTheDocument())
  expect(screen.getByRole('button', { name: '拒绝' })).toHaveClass('danger')
  expect(document.querySelector('pre.is-command')?.textContent).toBe('pwd\nls -la')
})

it('普通 Error 文本中的 409 不构成结构化冲突', async () => {
  // 测试意图：只有 ApiError(status=409) 触发不可恢复围栏，响应文本不参与判断。
  vi.spyOn(harnessService, 'decideApproval').mockRejectedValue(new Error('409 stale transport'))
  render(<ApprovalCard {...props} />, { wrapper })
  fireEvent.click(screen.getByRole('button', { name: '允许' }))
  await screen.findByText('409 stale transport')
  expect(screen.getByRole('button', { name: '允许' })).toBeEnabled()
  expect(document.querySelector('.is-non-recoverable')).not.toBeInTheDocument()
})

it.each(['ALLOWED', 'DENIED'])('已决 %s 没有写入口', (decision) => {
  render(<ApprovalCard {...props} approval={{ decision }} />, { wrapper })
  expect(screen.queryByRole('button')).not.toBeInTheDocument()
  expect(document.querySelector('.is-completed')).toBeInTheDocument()
})

it('畸形审批 JSON 不隐藏完整调用参数，未知失败也能重试', async () => {
  vi.spyOn(harnessService, 'decideApproval').mockRejectedValue('transport error')
  render(<ApprovalCard {...props} approval="invalid" />, { wrapper })
  expect(document.querySelector('pre.is-command')?.textContent).toBe('pwd\nls -la')
  fireEvent.click(screen.getByRole('button', { name: '允许' }))
  await waitFor(() => expect(document.querySelector('.interaction-error-banner')).toBeInTheDocument())
  expect(screen.getByRole('button', { name: '允许' })).toBeEnabled()
})

it('多条目 edit 审批：有 review 时展示权威 diff，无 review 时禁用允许', () => {
  const argumentsJson = JSON.stringify({
    path: '/workspace/src/App.java',
    edits: [
      { old_string: 'const a = 1;', new_string: 'const a = 100;', replace_all: true },
      { old_string: 'const b = 2;', new_string: 'const b = 200;' },
    ],
  })
  const { rerender } = render(
    <ApprovalCard
      {...props}
      toolName="edit"
      argumentsJson={argumentsJson}
      approval={{
        required: true,
        editReview: {
          path: '/canonical/src/App.java',
          diff: '-1|const a = 1;\n+1|const a = 100;',
          sha256: '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
        },
      }}
    />,
    { wrapper },
  )

  // review 一旦存在就整体替换输入，用户只看真实文件变更。
  expect(screen.getByText('/canonical/src/App.java')).toBeInTheDocument()
  expect(document.querySelectorAll('.thread-tool-preview-input-block')).toHaveLength(0)
  expect(document.querySelector('.thread-tool-preview-body.is-edit')?.textContent)
    .toBe('-1|const a = 1;\n+1|const a = 100;')
  expect(screen.getByRole('button', { name: '允许' })).toBeEnabled()

  // 缺失 review：审批卡片仍处于等待预检的准备态，但允许必须禁用。
  rerender(
    <ApprovalCard
      {...props}
      toolName="edit"
      argumentsJson={argumentsJson}
      approval={{ required: true }}
    />,
  )
  expect(screen.getByRole('button', { name: '允许' })).toBeDisabled()
  expect(screen.getByRole('button', { name: '拒绝' })).toBeEnabled()
  expect(screen.getByText('未获取到有效的编辑审查信息，无法允许。')).toBeInTheDocument()
  expect(document.querySelector('.thread-tool-preview-preparing')).toBeInTheDocument()
  expect(document.querySelector('.thread-tool-preview-body.is-edit')).toBeNull()
})

it('本机审批以提交路径去重，同一 approvalId 在另一运行中仍可处理', async () => {
  const local: InteractionLocalApproval = {
    type: 'LOCAL_APPROVAL', interactionId: 'interaction', threadId: 'source-child', sessionId: 's',
    rootThreadId: 'source-child', spaceId: 'space', controlId: 'control', runId: 'run', approvalId: 'approval',
    toolName: 'Shell', argumentsJson: '{}', action: {}, truncated: false, subagent: false, createdAt: 1,
  }
  let complete!: () => void
  const decide = vi.spyOn(interactionService, 'decideLocalApproval')
    .mockImplementationOnce(() => new Promise(resolve => { complete = resolve }))
    .mockResolvedValue()
  render(<>
    <ApprovalCard {...props} local={local} />
    <ApprovalCard {...props} local={local} invocationId="other-view-id" />
    <ApprovalCard {...props} local={{ ...local, runId: 'another-run' }} />
  </>, { wrapper })
  const [allow, duplicate, otherRun] = screen.getAllByRole('button', { name: '允许' })
  await act(async () => {
    fireEvent.click(allow)
    fireEvent.click(duplicate)
    fireEvent.click(otherRun)
  })
  expect(decide.mock.calls.map(([thread, run, approval]) => [thread, run, approval])).toEqual([
    ['source-child', 'run', 'approval'], ['source-child', 'another-run', 'approval'],
  ])
  await act(async () => { complete() })
})

it('本机审批按原样展示参数，并把决定写回该次运行', async () => {
  const decide = vi.spyOn(interactionService, 'decideLocalApproval').mockResolvedValue()
  const onSuccess = vi.fn()
  render(
    <InteractionCardBody
      onSuccess={onSuccess}
      item={{
        type: 'LOCAL_APPROVAL', interactionId: 'interaction', threadId: 'source-child', sessionId: 's',
        rootThreadId: 'source-child', spaceId: 'space', controlId: 'control', runId: 'run', approvalId: 'approval-1',
        toolName: 'Edit', argumentsJson: '{"file_path":"/srv/a.txt","old_string":"before","new_string":"after"}',
        action: { kind: 'edit_file', target: '/srv/a.txt' }, truncated: true, reason: 'outside the project',
        subagent: true, errorCode: 'unsupported', createdAt: 1767225600000,
      }}
    />,
    { wrapper },
  )

  for (const text of ['/srv/a.txt', 'before', 'after', 'outside the project', '参数过长，未完整显示。']) {
    expect(screen.getByText(text)).toBeVisible()
  }
  expect(screen.getByText(/unsupported/)).toBeVisible()
  expect(screen.getByRole('button', { name: '允许' })).toBeEnabled()

  fireEvent.change(screen.getByRole('textbox'), { target: { value: ' not here ' } })
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: '拒绝' })) })
  expect(harnessService.getThreadSnapshot).not.toHaveBeenCalled()
  expect(onSuccess).not.toHaveBeenCalled()
  expect(decide).toHaveBeenCalledWith('source-child', 'run', 'approval-1', {
    decision: 'DENY', decisionId: expect.any(String), reason: 'not here',
  })
})
