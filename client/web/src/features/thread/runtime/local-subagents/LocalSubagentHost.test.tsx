import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { LocalSubagentToolDTO, LocalSubagentContentDTO, LocalSubagentDTO } from '@/shared/api/generated/contracts'
import { localSubagentService } from '@/shared/api/local-subagent-service'
import { setLocale } from '@/shared/i18n'
import { MessageList } from '../thread-panel/messages/MessageList'
import type { ToolDialogueMessage } from '../thread-timeline/thread-timeline-types'
import { matchLocalSubagent } from './local-subagent-context'
import { localSubagentMessages } from './local-subagent-messages'
import { mergeContent } from './local-subagent-queries'
import { LocalSubagentHost } from './LocalSubagentHost'

beforeEach(() => setLocale('zh-CN'))
afterEach(() => { vi.restoreAllMocks(); vi.useRealTimers() })

const subagent = (fields: Partial<LocalSubagentDTO> = {}): LocalSubagentDTO => ({
  runId: 'run', subagentId: 'spawn', toolCallId: 'spawn', title: 'Read files', status: 'COMPLETED', incomplete: false, createdAt: 1, ...fields,
})
const tool = (fields: Partial<LocalSubagentToolDTO> = {}): LocalSubagentToolDTO => ({
  callId: 'x', tool: 'Bash', state: 'ended', action: { kind: 'run_command', command: 'ls' }, input: '{"command":"ls"}', result: 'ok',
  output: { text: 'a.txt', truncated: false, bytes: '5', images: 0 }, ...fields,
})
const content = (fields: Partial<LocalSubagentContentDTO> = {}): LocalSubagentContentDTO => ({
  subagent: subagent(), revision: '9', items: [], ...fields,
})
const launch: ToolDialogueMessage = {
  id: 'call', role: 'tool', phase: 'call', subjectEntryId: 'entry', createdAt: 1, status: 'done', rendererKey: 'native',
  toolCallId: 'spawn', toolName: 'Agent', arguments: '{}', contents: [], native: { action: { kind: 'subagent' } },
}

function show(messages = [launch]) {
  return render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
    <LocalSubagentHost threadId="thread" version="1" messages={messages} jobs={[]}><MessageList messages={messages} /></LocalSubagentHost>
  </QueryClientProvider>)
}

it('从启动它的工具卡片打开，逐层进入嵌套的子 Agent 再返回', async () => {
  const user = userEvent.setup()
  vi.spyOn(localSubagentService, 'list').mockResolvedValue([
    subagent(), subagent({ subagentId: 'spawn/inner', parentId: 'spawn', toolCallId: 'inner', title: 'Inner work' }),
    subagent({ runId: 'other-run', subagentId: 'inner', toolCallId: 'inner' }),
  ])
  const read = vi.spyOn(localSubagentService, 'content').mockImplementation(async (_thread, _run, id) => id === 'spawn'
    ? content({ items: [
        { index: 0, kind: 'TEXT', text: 'Looking ' }, { index: 1, kind: 'TEXT', text: 'around' },
        { index: 2, kind: 'TOOL', tool: tool({ callId: 'inner', tool: 'Agent', action: { kind: 'subagent' }, input: '{}', output: null }) },
      ] })
    : content({ subagent: subagent({ subagentId: id, title: 'Inner work', incomplete: true }), items: [{ index: 0, kind: 'TOOL', tool: tool() }] }))
  show()

  await user.click(await screen.findByRole('button', { name: '查看子 Agent 执行' }))
  expect(await screen.findByText('Looking around')).toBeVisible()
  expect(screen.getByRole('heading', { name: 'Read files' })).toBeVisible()
  expect(screen.queryByRole('textbox')).toBeNull()
  expect(screen.queryByText('此 Agent 未提供过程文字。')).toBeNull()

  const log = screen.getByRole('log')
  await user.click(within(log).getByRole('button', { name: '查看子 Agent 执行' }))
  expect(await screen.findByRole('heading', { name: 'Inner work' })).toBeVisible()
  expect(await screen.findByText('部分内容因过大没有保存。 此 Agent 未提供过程文字。')).toBeVisible()
  expect(read).toHaveBeenLastCalledWith('thread', 'run', 'spawn/inner', '0')

  await user.click(screen.getByRole('button', { name: '回到父 Agent' }))
  expect(await screen.findByRole('heading', { name: 'Read files' })).toBeVisible()
  await user.click(screen.getByRole('button', { name: '回到父 Agent' }))
  await waitFor(() => expect(screen.queryByRole('heading')).toBeNull())
})

it('运行中只读取新增内容，结束后停止读取', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime })
  vi.spyOn(localSubagentService, 'list').mockResolvedValue([subagent({ status: 'RUNNING' })])
  const read = vi.spyOn(localSubagentService, 'content')
    .mockResolvedValueOnce(content({ subagent: subagent({ status: 'RUNNING' }), revision: '2', items: [{ index: 0, kind: 'TEXT', text: 'First' }] }))
    .mockResolvedValue(content({ revision: '3', items: [{ index: 1, kind: 'TEXT', text: ' second' }] }))
  show()
  await user.click(await screen.findByRole('button', { name: '查看子 Agent 执行' }))
  expect(await screen.findByText('First')).toBeVisible()
  await vi.advanceTimersByTimeAsync(1600)
  expect(await screen.findByText('First second')).toBeVisible()
  expect(read.mock.calls.map(call => call[3])).toEqual(['0', '2'])
  await vi.advanceTimersByTimeAsync(10_000)
  expect(read).toHaveBeenCalledTimes(2)
})

it('打开子 Agent 后仍能处理待审批的请求', async () => {
  const user = userEvent.setup()
  vi.spyOn(localSubagentService, 'list').mockResolvedValue([subagent({ status: 'RUNNING' })])
  vi.spyOn(localSubagentService, 'content').mockResolvedValue(content({ subagent: subagent({ status: 'RUNNING' }) }))
  render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
    <LocalSubagentHost threadId="31" version="1" messages={[launch]} jobs={[]} controls={<button>允许</button>}>
      <MessageList messages={[launch]} />
    </LocalSubagentHost>
  </QueryClientProvider>)
  await user.click(await screen.findByRole('button', { name: '查看子 Agent 执行' }))
  expect(await screen.findByRole('button', { name: '允许' })).toBeVisible()
  const log = await screen.findByRole('log', { busy: false })
  expect(log).not.toHaveTextContent(/发送消息|Enter/)
  expect(log).toHaveTextContent('暂无执行记录')
})

it('没有可能启动子 Agent 的调用时不查询', () => {
  const list = vi.spyOn(localSubagentService, 'list')
  show([{ ...launch, native: { action: { kind: 'run_command' } } }])
  expect(list).not.toHaveBeenCalled()
})

it('按调用或任务匹配，标识冲突时不猜测', () => {
  const child = subagent({ subagentId: 'child', toolCallId: null })
  expect(matchLocalSubagent([subagent(), child], { toolCallId: 'spawn', jobId: 'child' })?.subagentId).toBe('spawn')
  expect(matchLocalSubagent([child], { toolCallId: 'unknown', jobId: 'child' })).toBe(child)
  expect(matchLocalSubagent([subagent(), subagent({ runId: 'other' })], { toolCallId: 'spawn' })).toBeNull()
})

it('把过程条目还原为消息和工具状态', () => {
  const messages = localSubagentMessages([
    { index: 0, kind: 'THINKING', text: 'hm' }, { index: 1, kind: 'TEXT', text: 'A' }, { index: 2, kind: 'THINKING', text: 'more' },
    { index: 3, kind: 'TOOL', tool: tool({ input: 'plain', result: 'failed', output: { text: 'boom', truncated: false, bytes: '4', images: 0 } }) },
    { index: 4, kind: 'TOOL', tool: tool({ state: 'started', result: null, output: null }) },
  ], false)
  expect(messages.slice(0, 2)).toMatchObject([{ thinking: 'hm', text: 'A' }, { thinking: 'more', text: '' }])
  expect(messages.slice(2)).toMatchObject([
    { phase: 'call', arguments: '{"input":"plain"}', invocationStatus: 'FAILED' },
    { phase: 'result', errorMessage: 'boom' },
    { phase: 'call', invocationStatus: 'UNKNOWN' },
  ])
  expect(localSubagentMessages([{ index: 0, kind: 'TOOL', tool: tool({ state: 'started' }) }], true)).toMatchObject([{ invocationStatus: 'RUNNING' }])
})

it('增量内容替换同一序号的工具', () => {
  const known = content({ items: [{ index: 0, kind: 'TEXT', text: 'a' }, { index: 1, kind: 'TOOL', tool: tool({ state: 'started' }) }] })
  const next = content({ revision: '12', items: [{ index: 1, kind: 'TOOL', tool: tool() }] })
  expect(mergeContent(known, next).items.map(item => item.tool?.state)).toEqual([undefined, 'ended'])
})
