import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { EntryMessageBlock } from '@/features/thread/runtime/thread-panel/messages/EntryMessageBlock'
import { MessageList } from '@/features/thread/runtime/thread-panel/messages/MessageList'
import type {
  DialogueMessage,
  EntryAuditMessage,
} from '@/features/thread/runtime/thread-timeline/thread-timeline-types'

function event(
  kind: EntryAuditMessage['kind'],
  title: string,
): EntryAuditMessage {
  return {
    id: `entry-${kind}`,
    role: 'entry',
    kind,
    title,
    text: `${title} 的摘要`,
    subjectEntryId: `entry-${kind}`,
    createdAt: 1785232800000,
    status: 'done',
  }
}

describe('EntryMessageBlock', () => {
  it('renders an empty assistant as one line while preserving its turn usage', () => {
    // 空输出仍是独立事实；关闭回合的统计摘要保持可见。
    const messages: DialogueMessage[] = [
      {
        ...event('empty_message', '返回内容为空'),
        id: 'entry:assistant-empty',
        subjectEntryId: 'assistant-empty',
        text: '',
      },
      {
        id: 'usage', role: 'meta', kind: 'turn_usage', subjectEntryId: 'assistant-empty',
        endEntryId: 'turn-end', text: '↑10 · ↓0 · R0 · W0 · — · cache 0.00% · 0 tok/s',
        turnUsage: {
          input: 10, output: 0, cacheRead: 0, cacheWrite: 0, reasoning: null,
          providerTotal: null, cost: null, decodeTokens: 0, decodeDurationMillis: 1000,
        },
        createdAt: 1000,
      },
    ]
    const { container } = render(<MessageList messages={messages} />)
    const empty = container.querySelector('[data-entry-kind="empty_message"]')
    expect(empty).toHaveClass('is-inline')
    expect(empty?.querySelectorAll('.thread-entry-title')).toHaveLength(1)
    expect(empty).toHaveTextContent('返回内容为空')
    expect(empty).not.toHaveTextContent('ASSISTANT')
    expect(empty).not.toHaveTextContent('Entry')
    expect(empty?.querySelector('.thread-entry-text')).toBeNull()
    expect(empty?.querySelector('button')).toBeNull()
    expect(container.querySelector('[data-turn-end="turn-end"]')).toHaveTextContent('↑10 · ↓0')
    expect(container.querySelector('[data-turn-end="turn-end"]')).toBeInTheDocument()
  })

  it('shows setting events as a single accessible line', () => {
    // 测试意图：配置变更只占一行，完整值保留在 title 属性以便悬停查看。
    const { container } = render(<EntryMessageBlock message={event('settings_change', '模型改为 p/m (high)')} />)
    expect(screen.getByText('模型改为 p/m (high)')).toHaveAttribute('title', '模型改为 p/m (high)')
    expect(container.querySelector('.thread-entry-text')).not.toBeInTheDocument()
    expect(container.querySelector('.thread-entry-payload')).not.toBeInTheDocument()
  })

  it('renders semantic Entry variants through the portable timeline contract', () => {
    const { container } = render(
      <>
        <EntryMessageBlock message={event('root', '会话开始')} />
        <EntryMessageBlock message={event('unsupported_message', '无法识别消息 Entry')} />
        <EntryMessageBlock message={event('unknown_entry', '未识别 Entry')} />
      </>,
    )

    expect(screen.getByText('会话开始')).toBeInTheDocument()
    expect(screen.getByText('无法识别消息 Entry')).toBeInTheDocument()
    expect(screen.getByText('未识别 Entry')).toBeInTheDocument()
    expect(container.querySelector('[data-entry-kind="root"] svg')).toBeInTheDocument()
    expect(container.querySelector('[data-entry-kind="unsupported_message"] svg')).toBeInTheDocument()
    expect(container.querySelector('[data-entry-kind="unknown_entry"] svg')).toBeInTheDocument()
  })

  it('renders unsupported_message with its summary', () => {
    render(
      <EntryMessageBlock message={event('unsupported_message', '无法识别消息 Entry')} />,
    )

    expect(screen.getByText('无法识别消息 Entry 的摘要')).toBeInTheDocument()
  })
})
