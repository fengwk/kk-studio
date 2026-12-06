import { render, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { AssistantMessageBlock } from '@/features/thread/runtime/thread-panel/messages/AssistantMessageBlock'
import { UserMessageBlock } from '@/features/thread/runtime/thread-panel/messages/UserMessageBlock'

const summary = {
  sharedContextInjected: false,
  nativeToolCallCount: 18,
  nativeTools: [{
    toolName: 'SHELL' as const,
    inputSummary: 'RECORDED' as const,
    outputSummary: 'EMPTY' as const,
    status: 'COMPLETED' as const,
    exitCode: 0,
    fileChangeCount: 2,
  }, {
    toolName: 'READ' as const,
    inputSummary: 'NOT_RECORDED' as const,
    outputSummary: 'RECORDED' as const,
    status: 'FAILED' as const,
    exitCode: null,
    fileChangeCount: 0,
  }, ...Array.from({ length: 14 }, () => ({
    toolName: 'OTHER' as const,
    inputSummary: 'EMPTY' as const,
    outputSummary: 'NOT_RECORDED' as const,
    status: 'UNKNOWN' as const,
    exitCode: null,
    fileChangeCount: 0,
  }))],
}

describe('LocalHistorySummaryBlock', () => {
  it('renders accessible native tool facts and the count beyond the sixteen visible summaries', () => {
    setLocale('en-US')
    render(
      <AssistantMessageBlock
        message={{
          id: 'assistant-entry',
          role: 'assistant',
          subjectEntryId: 'assistant-entry',
          text: 'Response',
          createdAt: 1,
          status: 'done',
          localHistory: summary,
        }}
      />,
    )

    const toolList = screen.getByRole('list', { name: 'Native tool calls' })
    const tools = within(toolList).getAllByRole('listitem')
    expect(tools).toHaveLength(16)
    const tool = tools[0]!
    const failedTool = tools[1]!
    expect(within(tool).getByText('Shell')).toBeInTheDocument()
    expect(within(tool).getByText('Completed')).toBeInTheDocument()
    expect(within(tool).getByText('Input')).toBeInTheDocument()
    expect(within(tool).getByText('Recorded')).toBeInTheDocument()
    expect(within(tool).getByText('Output')).toBeInTheDocument()
    expect(within(tool).getByText('Empty')).toBeInTheDocument()
    expect(within(tool).getByText('Exit code')).toBeInTheDocument()
    expect(within(tool).getByText('0')).toBeInTheDocument()
    expect(within(tool).getByText('File changes')).toBeInTheDocument()
    expect(within(tool).getByText('2')).toBeInTheDocument()
    expect(within(failedTool).getByText('Read')).toBeInTheDocument()
    expect(within(failedTool).getByText('Failed')).toBeInTheDocument()
    expect(within(failedTool).getByText('Not recorded')).toBeInTheDocument()
    expect(screen.getByText('And 2 more')).toBeInTheDocument()
  })

  it('renders the server-projected injected-context marker on its user transcript entry', () => {
    setLocale('en-US')
    render(
      <UserMessageBlock
        message={{
          id: 'user-entry',
          role: 'user',
          subjectEntryId: 'user-entry',
          text: '',
          contents: [],
          createdAt: 1,
          status: 'done',
          localHistory: {
            sharedContextInjected: true,
            nativeToolCallCount: 0,
            nativeTools: [],
          },
        }}
      />,
    )

    expect(screen.getByText('Injected context')).toBeInTheDocument()
  })
})
