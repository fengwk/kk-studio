import { render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { ThreadDebugPreviewColumn } from '@/features/thread/runtime/thread-panel/ThreadDebugPreviewColumn'
import type { ThreadRequestSummaryData } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { setLocale } from '@/shared/i18n'

function sampleSummary(overrides: Partial<ThreadRequestSummaryData> = {}): ThreadRequestSummaryData {
  return {
    messages: [
      { role: 'USER', contentCount: 1 },
      { role: 'ASSISTANT', contentCount: 2 },
    ],
    ...overrides,
  }
}

function renderColumn(summary: ThreadRequestSummaryData | null) {
  return render(
    <ThreadDebugPreviewColumn
      tabId="tab"
      tabPanelId="panel"
      wide
      summary={summary}
      loading={false}
      error={null}
    />,
  )
}

describe('ThreadDebugPreviewColumn', () => {
  beforeEach(() => {
    setLocale('zh-CN')
  })

  afterEach(() => {
    setLocale('zh-CN')
  })

  it('renders only the request history summary', () => {
    renderColumn(sampleSummary())

    const summaryTitle = screen.getByText('请求历史摘要 · JSON')
    const summary = document.querySelector('.thread-debug-summary-body')
    expect(summary).not.toBeNull()
    expect(summary).toHaveAttribute('tabindex', '0')
    expect(summary).toHaveTextContent('"contentCount": 1')
    expect(summaryTitle).toBeInTheDocument()
    expect(screen.queryByText('模型')).not.toBeInTheDocument()
    expect(screen.queryByText('环境')).not.toBeInTheDocument()
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
  })

  it('shows a neutral placeholder without an alert when there is no summary', () => {
    renderColumn(sampleSummary({ messages: null }))

    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(screen.getByText('暂无请求摘要')).toBeInTheDocument()
    expect(screen.queryByText('请求历史摘要 · JSON')).not.toBeInTheDocument()
  })

  it('renders localized summary in en-US', () => {
    setLocale('en-US')
    renderColumn(sampleSummary())

    expect(screen.getByText('Request History Summary · JSON')).toBeInTheDocument()
    expect(screen.getByText(/"contentCount": 1/)).toBeInTheDocument()
    expect(screen.queryByText('Model')).not.toBeInTheDocument()
    expect(screen.queryByText('Environment')).not.toBeInTheDocument()
  })

  it('shows the localized neutral placeholder in en-US', () => {
    setLocale('en-US')
    renderColumn(sampleSummary({ messages: null }))

    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(screen.getByText('No request summary')).toBeInTheDocument()
  })
})
