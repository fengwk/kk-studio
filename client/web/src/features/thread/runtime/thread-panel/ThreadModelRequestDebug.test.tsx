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
    planningError: null,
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

  it('renders the structure summary with model and environment and no removed sections or actions', () => {
    render(<ThreadModelRequestDebug debug={sampleDebug()} />)

    expect(screen.getByText('请求历史摘要 · JSON')).toBeInTheDocument()
    const summary = document.querySelector('.thread-debug-summary-body')
    expect(summary).not.toBeNull()
    expect(summary).toHaveAttribute('tabindex', '0')
    expect(summary).toHaveTextContent('"contentCount": 1')

    expect(screen.getByText('模型名称')).toBeInTheDocument()
    expect(screen.getByText('MiniMax-M2.7 (default)')).toHaveClass('ui-mono')
    const environment = screen.getByText('dev-node')
    expect(environment.closest('footer')).toHaveClass('thread-debug-environment')
    expect(environment).toHaveClass('is-neutral')

    expect(screen.queryByText('系统提示词')).not.toBeInTheDocument()
    expect(screen.queryByText(/工具 \d+ 纳入请求/)).not.toBeInTheDocument()
    expect(screen.queryByText('子 Agent：')).not.toBeInTheDocument()
    expect(screen.queryByText('缓存：')).not.toBeInTheDocument()
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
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

    expect(screen.getByText('Request History Summary · JSON')).toBeInTheDocument()
    expect(screen.getByText('Model Name')).toBeInTheDocument()
    expect(screen.getByText('MiniMax-M2.7')).toBeInTheDocument()
    expect(screen.getByText('Currently planned tool environment')).toBeInTheDocument()
    expect(screen.getByText('No environment selected')).toHaveClass('is-neutral')
  })

  it('shows the planning failure alert instead of a summary when the summary is unavailable', () => {
    render(
      <ThreadModelRequestDebug
        debug={sampleDebug({ planningError: 'REQUEST_PREVIEW_UNAVAILABLE', historySummary: undefined })}
      />,
    )

    expect(screen.getByRole('alert')).toHaveTextContent('规划错误: REQUEST_PREVIEW_UNAVAILABLE')
    expect(screen.queryByText('请求历史摘要 · JSON')).not.toBeInTheDocument()
    expect(screen.getByText('dev-node')).toBeInTheDocument()
  })
})
