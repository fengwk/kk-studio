import { render, screen, fireEvent } from '@testing-library/react'
import { expect, it } from 'vitest'
import { projectDurableEntry } from './entry-projection'
import type { EntryProjectionContext } from './entry-projection-context'
import type { DialogueMessage } from './thread-timeline-types'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'
import { EntryMessageBlock } from '../thread-panel/messages/EntryMessageBlock'
import { ModelAttemptFailureMessageBlock } from '../thread-panel/messages/ModelAttemptFailureMessageBlock'
import { AssistantMessageBlock } from '../thread-panel/messages/AssistantMessageBlock'
import { stepAgentLabel } from './step-footer'
import { parseSettingsSnapshot, projectSettingsChanges, projectRootSettings } from './entry-event-projection'
import { setLocale } from '@/shared/i18n'

function fixture() {
  const messages: DialogueMessage[] = []
  const context: EntryProjectionContext = { pendingTurnSummary: null, lastSettings: null }
  let id = 0
  return { messages, project: (entryType: string, payload: unknown) => projectDurableEntry({ entryId: `${++id}`, entryType, payload, createdAt: 0, usageCost: null } as HarnessSessionEntryDTO, messages, new Map(), context) }
}
it('keeps notices once per step, around content and errors, across executions', () => {
  const { messages, project } = fixture()
  for (const controlId of ['a', 'a', 'b']) {
    project('TURN_START', { controlId, settings: { agentId: 'agent-1', agentName: 'pi', execution: { driver: 'local', settings: { model: 'claude' }, modelName: 'claude' } } })
    project('MESSAGE', { message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'Result' }] }, assistantMetadata: { nativeStep: { gapBefore: true, truncated: true } } })
    project('ASSISTANT_ERROR', { error: { code: 'HISTORY_GAP', message: 'raw detail' } })
    project('TURN_END', {})
  }
  expect(messages.map(m => m.role === 'entry' ? m.title : m.role)).toEqual(Array.from({ length: 3 }, () => ['部分过程记录缺失', 'assistant', 'model_attempt_failure', '此步骤内容不完整', 'meta']).flat())
  render(<>{messages.map(m => m.role === 'entry' ? <EntryMessageBlock key={m.id} message={m} /> : null)}</>)
  expect(screen.getAllByText('部分过程记录缺失')).toHaveLength(3)
  expect(screen.getAllByText('此步骤内容不完整')).toHaveLength(3)
})
it('keeps ordinary failures without attempts as summaries', () => {
  const { messages, project } = fixture()
  project('ASSISTANT_ERROR', { error: { code: 'AUTHENTICATION', message: 'raw English detail' } })
  expect(messages).toMatchObject([{ role: 'assistant', text: '模型认证失败', status: 'error' }])
})
it.each([
  ['LOCAL_INPUT_UNCERTAIN', '本机程序已结束，无法确认这条消息是否送达。'],
  ['LOCAL_INPUT_UNANSWERED', '本机程序收到了这条消息，但在回复前已结束。'],
  ['LOCAL_INPUT_HANDLED', '本机程序直接处理了这条输入，没有模型回复。'],
  ['HISTORY_GAP', '过程记录缺失，无法确认最终结果。'],
  ['LOCAL_PROTOCOL_ERROR', '本机程序返回了无法识别的内容，执行已停止。'],
  ['RUNTIME_EXITED', '本机程序意外退出。'],
  ['SESSION_OPEN_FAILED', '本机程序未能启动会话。请在该机器的终端中确认它已安装并完成登录。'],
  ['LAUNCH_FAILED', '未能在该机器上启动本机程序。'],
])('localizes %s and exposes raw details only when expanded', (code, title) => {
  const { messages, project } = fixture()
  project('ASSISTANT_ERROR', { error: { code, message: 'raw English detail' } })
  const failure = messages[0]
  if (failure.role !== 'model_attempt_failure') throw Error('Expected failure')
  render(<ModelAttemptFailureMessageBlock message={failure} />)
  expect(screen.getByText(title)).toBeVisible()
  // 本地步骤不是模型请求，不得显示请求次数。
  expect(screen.queryByText(/请求 #/)).not.toBeInTheDocument()
  expect(screen.getByText('raw English detail', { exact: false })).not.toBeVisible()
  fireEvent.click(screen.getByText('错误码'))
  expect(screen.getByText('raw English detail', { exact: false })).toBeVisible()
})
it('omits whitespace-only assistant content and retains the step footer', () => {
  const { messages, project } = fixture()
  project('TURN_START', { settings: { agentId: 'agent-1', agentName: 'pi', execution: { driver: 'local', settings: { model: 'claude' }, modelName: 'claude' } } })
  project('MESSAGE', { message: { role: 'ASSISTANT', contents: [{ type: 'text', text: '  \n' }] } })
  project('TURN_END', {})
  expect(messages.map(m => m.role)).toEqual(['meta'])
  const { container } = render(<AssistantMessageBlock message={{ id: 'empty', subjectEntryId: 'empty', role: 'assistant', text: '  ', createdAt: 0, status: 'done' }} />)
  expect(container.querySelector('.thread-block')).toBeNull()
})
it('uses settings.agentName and agentId in step and execution events', () => {
  const settings = parseSettingsSnapshot({
    agentId: 'agent-1',
    agentName: 'pi',
    execution: { driver: 'local', settings: { model: 'claude' }, modelName: 'claude' },
  })!
  const entry = { entryId: 'start', createdAt: 0 } as HarnessSessionEntryDTO
  expect(stepAgentLabel({ settings })).toBe('pi')
  expect(projectRootSettings(entry, settings).title).toContain('pi')
  expect(projectSettingsChanges(entry, { ...settings, agentName: 'renamed' }, settings)).toEqual([])
  expect(projectSettingsChanges(entry, { ...settings, agentId: 'agent-2', agentName: 'other' }, settings)[0].title).toContain('pi')
  setLocale('en-US')
  expect(stepAgentLabel({ settings: { agentName: null } })).toBe('Deleted agent')
})
