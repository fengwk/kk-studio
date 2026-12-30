import { act, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ModelAttemptFailureMessageBlock } from '@/features/thread/runtime/thread-panel/messages/ModelAttemptFailureMessageBlock'
import { retryCountdownSeconds } from '@/features/thread/runtime/thread-panel/messages/retry-countdown'
import type { ModelAttemptFailureDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { setLocale } from '@/shared/i18n'

function message(
  overrides: Partial<ModelAttemptFailureDialogueMessage> = {},
): ModelAttemptFailureDialogueMessage {
  return {
    id: 'failure-1',
    role: 'model_attempt_failure',
    subjectEntryId: null,
    createdAt: Date.parse('2026-07-28T10:00:00Z'),
    status: 'done',
    attempt: 1,
    sequence: '2',
    text: 'partial output',
    thinking: 'partial thinking',
    errorCode: 'TRANSIENT',
    errorMessage: 'Execution failed',
    failedAt: Date.parse('2026-07-28T10:00:00Z'),
    retryAt: Date.parse('2026-07-28T10:00:05Z'),
    nextAttempt: 2,
    generationId: 'model-1',
    ...overrides,
  }
}

describe('ModelAttemptFailureMessageBlock', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-07-28T10:00:02Z'))
  })

  afterEach(() => {
    vi.useRealTimers()
    setLocale('zh-CN')
  })

  it('keeps the request number and countdown beside the title above partial content', () => {
    render(<ModelAttemptFailureMessageBlock message={message()} />)

    const title = screen.getByText('模型服务暂时不可用', { selector: 'strong' })
    expect(title.nextElementSibling).toBe(screen.getByText('请求 #1'))
    expect(title.parentElement).toContainElement(screen.getByText('3 秒后重试（请求 #2）'))
    expect(screen.getByText('partial output')).toBeInTheDocument()
    expect(screen.getByText('partial thinking')).toBeInTheDocument()
  })

  it.each([
    ['CONTEXT_LIMIT', '上下文超出模型限制'],
    ['REQUEST_BODY_LIMIT', '请求体超出模型限制'],
    ['AUTHENTICATION', '模型认证失败'],
    ['BILLING', '账户余额或配额不足'],
    ['TRANSIENT', '模型服务暂时不可用'],
    ['OUTBOUND_PROXY_CONFLICT', '系统代理阻止了请求所需的直连。请将目标主机添加到 backendNetwork.noProxyHosts。'],
  ])('uses the localized %s title instead of the generic title and code', (errorCode, label) => {
    render(<ModelAttemptFailureMessageBlock message={message({ errorCode })} />)

    expect(screen.getByText(label, { selector: 'strong' })).toBeInTheDocument()
    expect(screen.queryByText('模型请求失败')).not.toBeInTheDocument()
    expect(screen.queryByText(errorCode)).not.toBeInTheDocument()
  })

  it.each([
    ['AUTHENTICATION', 'Model authentication failed'],
    ['OUTBOUND_PROXY_CONFLICT', 'The system proxy blocks a required direct connection. Add the host to backendNetwork.noProxyHosts.'],
  ])('shows only the English headline and request number for terminal %s', (errorCode, label) => {
    setLocale('en-US')
    const { container } = render(
      <ModelAttemptFailureMessageBlock
        message={message({ errorCode, text: '', thinking: '', retryAt: null, nextAttempt: null })}
      />,
    )

    expect(screen.getByText(label, { selector: 'strong' })).toBeInTheDocument()
    expect(container.textContent).toBe(`${label}Request #1`)
    expect(container).not.toHaveTextContent(/Execution failed|Raw response/)
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
  })

  it('changes to the stable retrying copy at retryAt and clears its timer on unmount', () => {
    const { unmount } = render(<ModelAttemptFailureMessageBlock message={message()} />)

    act(() => {
      vi.advanceTimersByTime(3000)
    })
    expect(screen.getByText('正在重试（请求 #2）')).toBeInTheDocument()

    unmount()
    expect(vi.getTimerCount()).toBe(0)
  })

  it('ticks at the deadline boundaries instead of freezing at a wall-clock tick', () => {
    const now = Date.now() + 900
    vi.setSystemTime(now)
    render(<ModelAttemptFailureMessageBlock message={message({ retryAt: now + 1600 })} />)
    act(() => vi.advanceTimersByTime(600))
    expect(screen.getByText(/1 秒/u)).toBeInTheDocument()
    act(() => vi.advanceTimersByTime(1000))
    expect(screen.getByText('正在重试（请求 #2）')).toBeInTheDocument()
  })

  it('does not schedule a timer for terminal failures', () => {
    render(
      <ModelAttemptFailureMessageBlock
        message={message({ retryAt: null, nextAttempt: null })}
      />,
    )

    expect(screen.getByText('模型服务暂时不可用')).toBeInTheDocument()
    expect(screen.getByText('请求 #1')).toBeInTheDocument()
    expect(screen.queryByText(/重试/u)).not.toBeInTheDocument()
    expect(vi.getTimerCount()).toBe(0)
  })

  it('renders a durable retry as historical state without a countdown timer', () => {
    render(
      <ModelAttemptFailureMessageBlock
        message={message({
          subjectEntryId: 'entry-1',
          generationId: undefined,
        })}
      />,
    )

    expect(screen.getByText('已安排重试（请求 #2）')).toBeInTheDocument()
    expect(vi.getTimerCount()).toBe(0)
  })

  it('calculates remaining seconds without a polling interval', () => {
    expect(
      retryCountdownSeconds(Date.parse('2026-07-28T10:00:05Z'), Date.parse('2026-07-28T10:00:02.001Z')),
    ).toBe(3)
    expect(
      retryCountdownSeconds(Date.parse('2026-07-28T10:00:05Z'), Date.parse('2026-07-28T10:00:05Z')),
    ).toBe(0)
  })
})
