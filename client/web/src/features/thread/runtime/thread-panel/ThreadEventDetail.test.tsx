import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { ThreadEventDetail } from '@/features/thread/runtime/thread-panel/ThreadEventDetail'
import type { ThreadEventRecord } from '@/features/thread/runtime/thread-timeline/thread-events'

function createRecord(overrides: Partial<ThreadEventRecord> = {}): ThreadEventRecord {
  return {
    id: 'test-event-1',
    source: 'active-tool',
    entryId: null,
    turnStartEntryId: 'turn-1',
    turnNumber: 1,
    kind: 'ACTIVE_TOOL_INVOCATION',
    status: 'completed',
    title: 'ACTIVE_TOOL_INVOCATION',
    summary: 'shell · 已完成',
    createdAt: 1785232800000,
    details: [
      { label: '状态', value: '已完成' },
      { label: '调用 ID', value: 'inv-123' },
      { label: '参数', value: '{\n  "command": "echo test"\n}' },
      { label: '结果', value: '{\n  "stdout": "test\\n"\n}' },
    ],
    rawJson: '{\n  "id": "inv-123",\n  "status": "COMPLETED"\n}',
    ...overrides,
  }
}

describe('ThreadEventDetail', () => {
  it('renders structured details and pretty raw payload JSON without an entry heading or close button', () => {
    // 意图：验证事件详情面板直接展示结构化 details 与 rawJson，不渲染冗余的条目标题与右列关闭按钮。
    const record = createRecord()
    render(<ThreadEventDetail record={record} onClose={vi.fn()} />)

    expect(screen.queryByRole('heading', { level: 3 })).toBeNull()
    expect(screen.queryByRole('button', { name: /关闭/ })).toBeNull()
    expect(screen.getByLabelText('事件详情')).toBeInTheDocument()
    expect(screen.getByText('状态')).toBeInTheDocument()
    expect(screen.getByText('已完成')).toBeInTheDocument()
    expect(screen.getByText('调用 ID')).toBeInTheDocument()
    expect(screen.getByText('inv-123')).toBeInTheDocument()
    expect(screen.getByText('参数')).toBeInTheDocument()
    expect(screen.getByText(/echo test/)).toBeInTheDocument()
    expect(screen.getByText('结果')).toBeInTheDocument()
    expect(screen.getByText(/test\\n/)).toBeInTheDocument()

    const payloadPre = document.querySelector('.thread-event-detail-payload')
    expect(payloadPre).not.toBeNull()
    expect(payloadPre).toHaveClass('ui-code', 'thread-event-detail-payload')
    expect(payloadPre).toHaveAttribute('tabindex', '0')
    expect(payloadPre?.textContent).toContain('"id": "inv-123"')
    expect(payloadPre?.textContent).toContain('"status": "COMPLETED"')
  })

  it('calls onClose when pressing Escape on the detail panel', () => {
    // 意图：验证无右列关闭按钮时，在事件详情面板内按 Escape 仍触发 onClose 局部关闭详情。
    const onClose = vi.fn()
    const record = createRecord()
    render(<ThreadEventDetail record={record} onClose={onClose} />)

    const panel = screen.getByLabelText('事件详情')
    expect(panel).toHaveFocus()
    fireEvent.keyDown(panel, { key: 'Escape' })
    expect(onClose).toHaveBeenCalledTimes(1)
  })

  it('falls back to summary when rawJson is null', () => {
    // 意图：验证当事件记录无 rawJson 时，payload 区域兜底展示 summary。
    const record = createRecord({ rawJson: null, summary: 'fallback summary text' })
    render(<ThreadEventDetail record={record} onClose={vi.fn()} />)

    const payloadPre = document.querySelector('.thread-event-detail-payload')
    expect(payloadPre?.textContent).toBe('fallback summary text')
  })

  it('omits details list when details array is empty', () => {
    // 意图：验证当 details 数组为空时，不渲染空的 .ui-kv 元素。
    const record = createRecord({ details: [] })
    render(<ThreadEventDetail record={record} onClose={vi.fn()} />)

    expect(document.querySelector('.ui-kv')).toBeNull()
    expect(document.querySelector('.thread-event-detail-payload')).not.toBeNull()
  })

  it('renders long (>128 chars) multiline JSON error details and full rawJson payload untruncated in debug view', () => {
    // 意图：验证 /debug 详情面板中，结构化详情行与 rawJson 区域完整展示超长多行原始错误体（含请求 ID、供应商错误码、自定义参数），即使摘要在列表中被截断，详情区仍全量可见
    const rawError = [
      'HTTP 400',
      '{',
      '  "error": {',
      '    "message": "upstream context length exceeded: tokens=145000 max=128000. 详情：超过上下文限制",',
      '    "type": "invalid_request_error",',
      '    "param": "prompt_tokens",',
      '    "code": "context_exceeded",',
      '    "request_id": "req_debug_trace_8877665544_vendor_xyz"',
      '  }',
      '}',
    ].join('\n')
    expect(rawError.length).toBeGreaterThan(128)

    const rawJson = JSON.stringify(
      {
        attempt: 1,
        sequence: '0',
        error: {
          code: 'HTTP_400',
          message: rawError,
        },
      },
      null,
      2,
    )

    const record = createRecord({
      kind: 'MODEL_ATTEMPT_FAILURE',
      title: 'MODEL_ATTEMPT_FAILURE',
      summary: 'attempt 1 · HTTP_400', // 列表预览摘要仅简短文字
      details: [
        { label: '错误代码', value: 'HTTP_400' },
        { label: '错误信息', value: rawError },
      ],
      rawJson,
    })

    const { container } = render(<ThreadEventDetail record={record} onClose={vi.fn()} />)

    // 验证 dl/dd 中结构化呈现未被截断的超长错误信息
    expect(screen.getByText('错误信息')).toBeInTheDocument()
    const ddElements = container.querySelectorAll('dd')
    expect(ddElements[1]?.textContent).toBe(rawError)

    // 验证 pre 区域精确呈现 rawJson
    const payloadPre = container.querySelector('.thread-event-detail-payload')
    expect(payloadPre?.textContent).toBe(record.rawJson)
  })

  // 意图：选中历史 ASSISTANT 模型调用 Entry 时,详情提供按需读取调用前请求的只读入口。
  it('offers an on-demand historical request preview for a durable assistant entry', () => {
    const onRequestHistoricalPreview = vi.fn()
    const record = createRecord({
      source: 'entry',
      entryId: 'assistant-entry-1',
      kind: 'ASSISTANT_MESSAGE',
      title: 'ASSISTANT',
      historicalPreviewEligible: true,
    })

    render(
      <ThreadEventDetail
        record={record}
        onClose={vi.fn()}
        onRequestHistoricalPreview={onRequestHistoricalPreview}
      />,
    )

    const button = screen.getByTestId('historical-request-preview')
    expect(button).toHaveTextContent('历史请求预览')
    expect(button).toHaveAttribute('title', '历史请求预览：按当前目录与提供商定义重建，非当时发送原文')
    fireEvent.click(button)
    expect(onRequestHistoricalPreview).toHaveBeenCalledWith('assistant-entry-1')
  })

  // 意图：携带真实模型输出 metadata 的 COMPACTION 结果同样提供该入口（其请求前缀按其 durable TURN_START 重建）。
  it('offers the historical request preview for a compaction result with real model metadata', () => {
    const onRequestHistoricalPreview = vi.fn()
    const record = createRecord({
      source: 'entry',
      entryId: 'compaction-entry-1',
      kind: 'COMPACTION',
      title: 'COMPACTION',
      historicalPreviewEligible: true,
    })

    render(
      <ThreadEventDetail
        record={record}
        onClose={vi.fn()}
        onRequestHistoricalPreview={onRequestHistoricalPreview}
      />,
    )

    const button = screen.getByTestId('historical-request-preview')
    fireEvent.click(button)
    expect(onRequestHistoricalPreview).toHaveBeenCalledWith('compaction-entry-1')
  })

  // 意图：带 tool_call 的 ASSISTANT 输出携带 metadata 同样提供历史请求预览入口。
  it('offers the historical request preview for an assistant tool_call entry with metadata', () => {
    const onRequestHistoricalPreview = vi.fn()
    const record = createRecord({
      source: 'entry',
      entryId: 'tool-call-entry-1',
      kind: 'TOOL_CALL',
      title: 'ASSISTANT',
      historicalPreviewEligible: true,
    })

    render(
      <ThreadEventDetail
        record={record}
        onClose={vi.fn()}
        onRequestHistoricalPreview={onRequestHistoricalPreview}
      />,
    )

    const button = screen.getByTestId('historical-request-preview')
    expect(button).toHaveTextContent('历史请求预览')
    fireEvent.click(button)
    expect(onRequestHistoricalPreview).toHaveBeenCalledWith('tool-call-entry-1')
  })

  // 意图：纯摘要（无真实模型输出 metadata）没有可重建的请求，不提供入口。
  it('does not offer the historical request preview for a pure compaction summary', () => {
    render(
      <ThreadEventDetail
        record={createRecord({
          source: 'entry',
          entryId: 'compaction-entry-2',
          kind: 'COMPACTION',
          title: 'COMPACTION',
          historicalPreviewEligible: false,
        })}
        onClose={vi.fn()}
        onRequestHistoricalPreview={vi.fn()}
      />,
    )
    expect(screen.queryByTestId('historical-request-preview')).toBeNull()
  })

  // 意图：非模型调用 Entry（无 entryId 或非 ASSISTANT）不应提供该入口。
  it('does not offer the historical request preview when it is not an assistant entry', () => {
    render(
      <ThreadEventDetail
        record={createRecord({ source: 'entry', entryId: 'tool-entry-1', kind: 'TOOL_RESULT' })}
        onClose={vi.fn()}
        onRequestHistoricalPreview={vi.fn()}
      />,
    )
    expect(screen.queryByTestId('historical-request-preview')).toBeNull()

    render(
      <ThreadEventDetail
        record={createRecord({ source: 'entry', entryId: 'assistant-entry-2', kind: 'ASSISTANT_MESSAGE' })}
        onClose={vi.fn()}
      />,
    )
    expect(screen.queryByTestId('historical-request-preview')).toBeNull()
  })

  // 意图：nonmodel 条目既无历史请求预览按钮，也不显示错误边界不支持提示；
  // 而模型错误/中止/重试边界（ASSISTANT_ERROR, ASSISTANT_ABORTED, MODEL_ATTEMPT_FAILURE）明确呈现 historicalUnavailable 提示。
  it('renders historicalUnavailable notice for error/aborted/failure boundaries and keeps nonmodel entries clean', () => {
    const errorRecord = createRecord({
      source: 'entry',
      entryId: 'err-entry-1',
      kind: 'ASSISTANT_ERROR',
      title: 'ASSISTANT_ERROR',
    })
    const { rerender } = render(
      <ThreadEventDetail record={errorRecord} onClose={vi.fn()} onRequestHistoricalPreview={vi.fn()} />,
    )
    expect(screen.queryByTestId('historical-request-preview')).toBeNull()
    expect(screen.getByText('当前记录不支持历史请求预览')).toBeInTheDocument()

    const abortedRecord = createRecord({
      source: 'entry',
      entryId: 'aborted-entry-1',
      kind: 'ASSISTANT_ABORTED',
      title: 'ASSISTANT_ABORTED',
    })
    rerender(<ThreadEventDetail record={abortedRecord} onClose={vi.fn()} onRequestHistoricalPreview={vi.fn()} />)
    expect(screen.queryByTestId('historical-request-preview')).toBeNull()
    expect(screen.getByText('当前记录不支持历史请求预览')).toBeInTheDocument()

    const attemptFailureRecord = createRecord({
      source: 'entry',
      entryId: 'failure-entry-1',
      kind: 'MODEL_ATTEMPT_FAILURE',
      title: 'MODEL_ATTEMPT_FAILURE',
    })
    rerender(<ThreadEventDetail record={attemptFailureRecord} onClose={vi.fn()} onRequestHistoricalPreview={vi.fn()} />)
    expect(screen.queryByTestId('historical-request-preview')).toBeNull()
    expect(screen.getByText('当前记录不支持历史请求预览')).toBeInTheDocument()

    const nonmodelRecord = createRecord({
      source: 'entry',
      entryId: 'user-entry-1',
      kind: 'USER_MESSAGE',
      title: 'USER',
    })
    rerender(<ThreadEventDetail record={nonmodelRecord} onClose={vi.fn()} onRequestHistoricalPreview={vi.fn()} />)
    expect(screen.queryByTestId('historical-request-preview')).toBeNull()
    expect(screen.queryByText('当前记录不支持历史请求预览')).toBeNull()
  })
})
