import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import { ThreadStatusFooter } from '@/features/thread/runtime/thread-panel/ThreadStatusFooter'
import { setLocale } from '@/shared/i18n'

/**
 * hover 只读明细按段分行：环境 / 上下文 / 用量（token、cache、费用）共 5 行，且没有冗余标题行。
 * 逐字文案由 catalog 拥有，Footer 与格式化测试均使用真实 catalog 验证。
 */
function hoverLines(element: Element): string[] {
  return (element.getAttribute('title') ?? '').split('\n')
}

describe('ThreadStatusFooter', () => {
  // 缺失最新调用上下文时，累计输入不能伪装成单次上下文占用。
  it('does not substitute aggregate usage for an unknown context estimate', () => {
    render(
      <ThreadStatusFooter
        branchUsage={{
          input: 300_000, output: 9, cacheRead: 10, cacheWrite: 0,
          reasoning: 0, providerTotal: 300_019, cost: { currency: 'USD', amount: '0.5' },
        }}
        contextWindow={128_000}
      />,
    )
    const footer = screen.getByLabelText('Thread 状态')
    expect(footer).not.toHaveTextContent('上下文')
    const title = hoverLines(lineOf(footer))
    expect(title[0]).toBe('未选择环境')
    // 分支累计输入 300000 绝不能冒充上下文占用。
    expect(title[1]).toBe('输入 token: 300000')
    expect(title.join('\n')).not.toContain('上下文')
    expect(title[1]).toContain('300000')
  })

  // 全部事实必须落在唯一一行，避免 Footer 因数据增多重新折行。
  it('renders all facts on a single line without wrapping', () => {
    render(<ThreadStatusFooter />)
    const footer = screen.getByLabelText('Thread 状态')
    const lines = [...footer.querySelectorAll('.thread-status-line')]
    expect(lines).toHaveLength(1)
    // 没有模型调用时 token 计数是真实的 0；费用与速率没有样本，不显示 0。
    expect(lines[0].textContent).toBe('未选择环境')
    expect(footer).not.toHaveTextContent('ctx')
    expect(footer.querySelectorAll('button')).toHaveLength(0)
    expect(footer.querySelector('.thread-status-line')).toBeVisible()
  })

  // 每段事实保留独立 span，保证精确文本定位不被分隔符或相邻字段干扰。
  it('keeps every fact addressable inside its own span', () => {
    render(
      <ThreadStatusFooter
        environment={{ environmentId: 'env-local-id', environmentName: 'local' }}
        environmentReady
        contextWindow={128_000}
        branchUsage={{
          input: 30, output: 9, cacheRead: 14, cacheWrite: 17,
          reasoning: 0, providerTotal: 70, cost: { currency: 'USD', amount: '0.5' },
          decodeTokens: 9, decodeDurationMillis: 500, contextInputTokens: 61,
        }}
      />,
    )
    const footer = screen.getByLabelText('Thread 状态')
    const spans = [...footer.querySelectorAll('.thread-status-line span')]
    expect(spans.map((span) => span.textContent)).toEqual([
      'local',
      '↑30 · ↓9 · 缓存 22.95% · $0.5 · 18 tok/s · 上下文 0%',
    ])
  })

  it('renders Environment identity as readonly facts', () => {
    render(
      <ThreadStatusFooter
        environment={{ environmentId: 'env-local-id', environmentName: 'local' }}
        environmentReady
      />,
    )

    const footer = screen.getByLabelText('Thread 状态')
    expect(footer).toHaveTextContent('local')
    expect(footer.querySelectorAll('button')).toHaveLength(0)
    expect(footer.querySelector('select, input, a')).toBeNull()
    expect(lineOf(footer).getAttribute('title')).toContain('环境：local')
  })

  // 验证在缺失 environmentName 时，规范回退为显示 environmentId 作为身份标识。
  it('falls back to environmentId when environmentName is omitted', () => {
    render(
      <ThreadStatusFooter
        environment={{ environmentId: 'env-uuid-42' }}
        environmentReady
      />,
    )

    const footer = screen.getByLabelText('Thread 状态')
    expect(footer).toHaveTextContent('env-uuid-42')
  })

  it('marks an unavailable binding without replacing it', () => {
    render(
      <ThreadStatusFooter
        environment={{ environmentId: 'env-dev-id', environmentName: 'dev' }}
        environmentReady={false}
      />,
    )

    const footer = screen.getByLabelText('Thread 状态')
    expect(footer).toHaveTextContent('dev · 不可用')
    expect(lineOf(footer).getAttribute('title')).toContain('环境：dev · 不可用')
  })

  // 单行按 | 连接环境/上下文/用量；hover 用完整数字与全称字段，且没有冗余的累计标题。
  it('joins facts with pipes and exposes a full-number hover readout', () => {
    render(
      <ThreadStatusFooter
        environment={{ environmentId: 'env-local-id', environmentName: 'local' }}
        environmentReady
        branchUsage={{
          input: 30,
          output: 9,
          cacheRead: 14,
          cacheWrite: 17,
          reasoning: 4,
          providerTotal: 70,
          cost: { currency: 'USD', amount: '0.5' },
          decodeTokens: 9,
          decodeDurationMillis: 500,
          contextInputTokens: 61,
        }}
        contextWindow={128_000}
      />,
    )

    const footer = screen.getByLabelText('Thread 状态')
    const lines = [...footer.querySelectorAll('.thread-status-line')]
    expect(lines).toHaveLength(1)
    expect(lines[0].textContent).toBe(
      'local ∣ ↑30 · ↓9 · 缓存 22.95% · $0.5 · 18 tok/s · 上下文 0%',
    )
    const title = hoverLines(lines[0])
    // 环境 + 上下文 + 用量两行（token/cache）+ 费用行：既无冗余的累计标题行，也没有被压缩成一行。
    expect(title[0]).toBe('环境：local')
    // 不照抄可见缩写，也不解释内部口径（分母、是否含首次请求）。
    expect(lines[0].getAttribute('title')).not.toContain('含首次请求')
    expect(lines[0].getAttribute('title')).not.toContain('累计')
    expect(footer.querySelectorAll('button')).toHaveLength(0)
  })

  // 零用量/无定价/无测速样本时，hover 仍给出完整数字并标注缺失项。
  it('renders zero usage, context and localized no-data placeholders on one line', () => {
    render(
      <ThreadStatusFooter
        branchUsage={{
          input: 0,
          output: 0,
          cacheRead: 0,
          cacheWrite: 0,
          reasoning: 0,
          providerTotal: 0,
          cost: null,
          decodeTokens: null,
          decodeDurationMillis: null,
          contextInputTokens: 0,
        }}
        contextWindow={128_000}
      />,
    )
    const footer = screen.getByLabelText('Thread 状态')
    const lines = [...footer.querySelectorAll('.thread-status-line')]
    expect(lines).toHaveLength(1)
    expect(lines[0].textContent).toBe(
      '未选择环境 ∣ ↑0 · ↓0 · 缓存 0.00% · 上下文 0%',
    )
    // 零用量/无定价/无测速样本时 hover 仍有完整 5 行结构。
    expect(hoverLines(lines[0]).join('\n')).not.toContain('—')
  })

  it('updates visible status and hover readouts when switching to English', () => {
    const { rerender } = render(
      <ThreadStatusFooter
        environment={{ environmentId: 'env-dev-id', environmentName: 'dev' }}
        environmentReady={false}
        contextWindow={128_000}
      />,
    )

    act(() => setLocale('en-US'))
    const line = lineOf(screen.getByLabelText('Thread status'))
    expect(line.textContent).toBe(
      'dev · unavailable',
    )
    const unavailableTitle = hoverLines(line)
    expect(unavailableTitle).toHaveLength(1)
    expect(unavailableTitle[0]).toBe('Environment: dev · unavailable')


    rerender(
      <ThreadStatusFooter
        environment={{ environmentId: 'env-dev-id', environmentName: 'dev' }}
        environmentReady
        contextWindow={128_000}
        branchUsage={{
          input: 30, output: 9, cacheRead: 14, cacheWrite: 17,
          reasoning: 0, providerTotal: 70, cost: { currency: 'USD', amount: '0.5' },
          decodeTokens: 9, decodeDurationMillis: 500, contextInputTokens: 61,
        }}
      />,
    )
    const readyTitle = hoverLines(line)
    expect(readyTitle.join('\n')).toContain('Input tokens: 30')
    expect(readyTitle[0]).toBe('Environment: dev')
    expect(line.textContent).toBe('dev ∣ ↑30 · ↓9 · Cache 22.95% · $0.5 · 18 tok/s · Context 0%')
  })

  it('renders ctx 11K/272K in zh-CN while preserving Thread 状态 aria-label', () => {
    act(() => setLocale('zh-CN'))
    render(
      <ThreadStatusFooter
        contextWindow={272_000}
        branchUsage={{
          input: 0, output: 0, cacheRead: 0, cacheWrite: 0,
          reasoning: 0, providerTotal: 0, cost: null, contextInputTokens: 11_000,
        }}
      />,
    )
    const footer = screen.getByLabelText('Thread 状态')
    expect(footer).toHaveTextContent('上下文 4%')
  })

  it('keeps status visible and provides an accessible Default/YOLO permission menu', async () => {
    const user = userEvent.setup()
    const onChange = vi.fn()
    act(() => setLocale('en-US'))
    render(
      <ThreadStatusFooter
        environment={{ environmentId: 'env-local-id', environmentName: 'local' }}
        environmentReady
        permission={{ yoloEnabled: false, disabled: false, onChange }}
      />,
    )

    const footer = screen.getByLabelText('Thread status')
    const line = lineOf(footer)
    expect(line).toBeVisible()
    expect(line).toHaveTextContent('local')

    const trigger = screen.getByRole('button', { name: 'Permission mode' })
    expect(trigger).toHaveTextContent('Default')
    await user.click(trigger)
    expect(trigger).toHaveAttribute('aria-expanded', 'true')
    expect(screen.getByRole('listbox', { name: 'Permission options' })).toBeVisible()
    expect(screen.getByRole('option', { name: 'Default' })).toHaveAttribute('aria-current', 'true')
    expect(screen.getByRole('option', { name: 'YOLO' })).toBeInTheDocument()

    await user.click(screen.getByRole('option', { name: 'YOLO' }))
    expect(onChange).toHaveBeenCalledExactlyOnceWith(true)
    expect(trigger).toHaveAttribute('aria-expanded', 'false')
    expect(trigger).toHaveTextContent('Default')
    expect(line).toBeVisible()
  })

  it('shows permission update errors inline and exposes loading state on the button', async () => {
    act(() => setLocale('en-US'))
    const onDismissError = vi.fn()
    const { rerender } = render(
      <ThreadStatusFooter permission={{
        yoloEnabled: false,
        disabled: true,
        loading: true,
        error: 'Permission could not be changed.',
        onDismissError,
        onChange: vi.fn(),
      }} />,
    )

    const trigger = screen.getByRole('button', { name: 'Permission mode' })
    expect(trigger).toBeDisabled()
    expect(trigger).toHaveAttribute('aria-busy', 'true')
    expect(screen.getByRole('alert')).toHaveTextContent('Permission could not be changed.')
    const dismissButton = screen.getByRole('button', { name: 'Dismiss error' })
    expect(dismissButton).toHaveClass('icon-button', 'thread-status-permission-error-dismiss')
    await userEvent.setup().click(dismissButton)
    expect(onDismissError).toHaveBeenCalledOnce()

    rerender(<ThreadStatusFooter permission={{
      yoloEnabled: false, disabled: true, loading: true, error: 'Permission could not be changed.', onChange: vi.fn(),
    }} />)
    expect(screen.getByRole('alert')).toHaveTextContent('Permission could not be changed.')
    expect(screen.queryByRole('button', { name: 'Dismiss error' })).toBeNull()

    rerender(<ThreadStatusFooter permission={{ yoloEnabled: false, disabled: false, onChange: vi.fn() }} />)
    expect(screen.queryByRole('alert')).toBeNull()
  })

  it('supports keyboard permission selection and disables permission changes when requested', async () => {
    const user = userEvent.setup()
    const onChange = vi.fn()
    act(() => setLocale('en-US'))
    const { rerender } = render(
      <ThreadStatusFooter permission={{ yoloEnabled: true, disabled: false, onChange }} />,
    )
    const trigger = screen.getByRole('button', { name: 'Permission mode' })
    expect(trigger).toHaveTextContent('YOLO')
    await user.click(trigger)
    expect(screen.getByRole('option', { name: 'YOLO' })).toHaveAttribute('aria-current', 'true')
    await user.keyboard('{ArrowUp}')
    const list = screen.getByRole('listbox')
    expect(list).toHaveFocus()
    expect(document.getElementById(list.getAttribute('aria-activedescendant') ?? ''))
      .toBe(screen.getByRole('option', { name: 'Default', selected: true }))
    await user.keyboard('{Enter}')
    expect(onChange).toHaveBeenCalledExactlyOnceWith(false)

    rerender(
      <ThreadStatusFooter permission={{ yoloEnabled: true, disabled: true, onChange }} />,
    )
    expect(screen.getByRole('button', { name: 'Permission mode' })).toBeDisabled()
    expect(lineOf(screen.getByLabelText('Thread status'))).toBeVisible()
    expect(onChange).toHaveBeenCalledTimes(1)
  })
})

function lineOf(footer: HTMLElement): HTMLElement {
  return footer.querySelector('.thread-status-line') as HTMLElement
}

describe('ThreadStatusFooter context window', () => {
  it('shows context usage without a limit when contextWindow is null', () => {
    render(
      <ThreadStatusFooter
        contextWindow={null}
        branchUsage={{
          input: 61, output: 9, cacheRead: 0, cacheWrite: 0,
          reasoning: 0, providerTotal: 70, cost: null,
          contextInputTokens: 61,
        }}
      />,
    )
    const footer = screen.getByLabelText('Thread 状态')
    expect(lineOf(footer)).toHaveTextContent(/ · 上下文 61$/)
  })
})
