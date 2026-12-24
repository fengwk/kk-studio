import { render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { ThreadModelRequestDebug } from '@/features/thread/runtime/thread-panel/ThreadModelRequestDebug'
import type { ThreadModelRequestDebugData } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { setLocale } from '@/shared/i18n'

function sampleDebug(
  overrides: Partial<ThreadModelRequestDebugData> = {},
): ThreadModelRequestDebugData {
  return {
    generatedAt: 1789948800,
    model: { modelName: 'MiniMax-M2.7', variant: 'default' },
    environmentName: 'dev-node',
    historySummary: {
      messages: [
        { role: 'USER', contentCount: 1 },
        { role: 'ASSISTANT', contentCount: 2 },
      ],
    },
    ...overrides,
  }
}

describe('ThreadModelRequestDebug', () => {
  beforeEach(() => {
    setLocale('zh-CN')
  })

  afterEach(() => {
    setLocale('zh-CN')
  })

  it('renders model and environment before the structure summary without removed sections or actions', () => {
    render(<ThreadModelRequestDebug debug={sampleDebug()} />)

    const modelLabel = screen.getByText('模型')
    const environmentLabel = screen.getByText('环境')
    const summaryTitle = screen.getByText('请求历史摘要 · JSON')
    const summary = document.querySelector('.thread-debug-summary-body')
    expect(summary).not.toBeNull()
    expect(summary).toHaveAttribute('tabindex', '0')
    expect(summary).toHaveTextContent('"contentCount": 1')

    expect(screen.getByText('MiniMax-M2.7 (default)')).toHaveClass('ui-mono')
    const environment = screen.getByText('dev-node')
    expect(environment).toHaveClass('is-neutral')
    expect(
      modelLabel.compareDocumentPosition(summaryTitle) & Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy()
    expect(
      environmentLabel.compareDocumentPosition(summaryTitle) & Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy()

    expect(screen.queryByText('系统提示词')).not.toBeInTheDocument()
    expect(screen.queryByText(/工具 \d+ 纳入请求/)).not.toBeInTheDocument()
    expect(screen.queryByText('子 Agent：')).not.toBeInTheDocument()
    expect(screen.queryByText('缓存：')).not.toBeInTheDocument()
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
  })

  it('shows a neutral placeholder without an alert when the idle thread has no summary', () => {
    render(
      <ThreadModelRequestDebug
        debug={sampleDebug({ historySummary: null })}
      />,
    )

    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(screen.getByText('暂无请求摘要')).toBeInTheDocument()
    expect(screen.getByText('模型')).toBeInTheDocument()
    expect(screen.getByText('MiniMax-M2.7 (default)')).toBeInTheDocument()
    expect(screen.getByText('环境')).toBeInTheDocument()
    expect(screen.getByText('dev-node')).toBeInTheDocument()
    expect(screen.queryByText('请求历史摘要 · JSON')).not.toBeInTheDocument()
  })

  it('renders localized summary and selection facts in en-US', () => {
    setLocale('en-US')
    render(
      <ThreadModelRequestDebug
        debug={sampleDebug({
          model: { modelName: 'MiniMax-M2.7', variant: null },
          environmentName: null,
        })}
      />,
    )

    expect(screen.getByText('Model')).toBeInTheDocument()
    expect(screen.getByText('Environment')).toBeInTheDocument()
    expect(screen.getByText('Request History Summary · JSON')).toBeInTheDocument()
    expect(screen.getByText('MiniMax-M2.7')).toBeInTheDocument()
    expect(screen.getByText('No environment selected')).toHaveClass('is-neutral')
  })

  it('shows the localized neutral placeholder when an idle thread has no summary in en-US', () => {
    setLocale('en-US')
    render(<ThreadModelRequestDebug debug={sampleDebug({ historySummary: null })} />)

    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(screen.getByText('No request summary')).toBeInTheDocument()
    expect(screen.getByText('Model')).toBeInTheDocument()
    expect(screen.getByText('Environment')).toBeInTheDocument()
  })
})
