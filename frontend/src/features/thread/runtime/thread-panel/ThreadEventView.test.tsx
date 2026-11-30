import { useRef, useState } from 'react'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ThreadEventView } from '@/features/thread/runtime/thread-panel/ThreadEventView'
import { ThreadEventDetail } from '@/features/thread/runtime/thread-panel/ThreadEventDetail'
import { useThreadPanelViewState } from '@/features/thread/runtime/thread-panel/useThreadPanelViewState'
import type { DebugInspectorSelection } from '@/features/thread/runtime/thread-panel/ThreadDebugInspector'
import type { ThreadEventRecord } from '@/features/thread/runtime/thread-timeline/thread-events'
import type { ThreadModelRequestDebugData } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { setLocale } from '@/shared/i18n'

function record(id: string, overrides: Partial<ThreadEventRecord> = {}): ThreadEventRecord {
  return {
    id,
    source: 'entry',
    entryId: id,
    turnStartEntryId: 'turn-1',
    turnNumber: 1,
    kind: 'ASSISTANT_MESSAGE',
    status: 'completed',
    title: `Event ${id}`,
    summary: `summary ${id}`,
    createdAt: 1785232800000,
    details: [{ label: 'Entry ID', value: id }],
    rawJson: '{"x":1}',
    ...overrides,
  }
}

/** 与真实 Pane 相同：选中由 hook 持有；未选中时详情关闭。 */
function Harness({
  events,
  initialScrollTop,
}: {
  events: ThreadEventRecord[]
  initialScrollTop?: number | null
}) {
  const transcriptBodyRef = useRef<HTMLDivElement>(null)
  const { selectedEventId, selectEvent, eventsBodyRef } = useThreadPanelViewState(
    'thread-1',
    transcriptBodyRef,
    events,
  )
  return (
    <ThreadEventView
      events={events}
      selectedEventId={selectedEventId}
      onSelectedEventIdChange={selectEvent}
      bodyRef={eventsBodyRef}
      initialScrollTop={initialScrollTop ?? null}
    />
  )
}

function listbox() {
  return screen.getByRole('listbox', { name: '事件' })
}

function selectedId() {
  const full = listbox().getAttribute('aria-activedescendant')
  if (!full) return null
  const match = full.match(/-event-(.+)$/)
  return match ? `thread-event-${match[1]}` : full
}

describe('ThreadEventView', () => {
  it('renders one compact row per event and starts with no selection', () => {
    const events = [record('e1'), record('e2', { status: 'running' })]
    render(<Harness events={events} />)
    expect(listbox()).toBeInTheDocument()
    const options = screen.getAllByRole('option')
    expect(options).toHaveLength(2)

    const first = options[0]!
    expect(first.className).toContain('thread-event')
    expect(first.className).toContain('kind-ASSISTANT_MESSAGE')
    expect(first.className).toContain('status-completed')
    expect(first.querySelector('[data-event-time]')?.textContent).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/)
    expect(first.querySelector('.thread-event-badge')?.textContent).toBe('Event e1')
    expect(first.querySelector('.thread-event-summary')?.textContent).toBe('summary e1')
    expect(selectedId()).toBeNull()
    expect(options.every((option) => !option.className.includes('active'))).toBe(true)
  })

  it('pins a next request preview above the independently scrolling event list', () => {
    render(
      <ThreadEventView
        events={[record('e1')]}
        selectedEventId={null}
        onSelectedEventIdChange={vi.fn()}
        debug={{
          kind: 'NEXT_REQUEST_PREVIEW',
          generatedAt: 1789948800,
          model: { modelName: 'MiniMax-M2.7', variant: 'default' },
          environmentName: null,
          systemInstruction: 'line1\nline2\nline3\nline4\nline5\nline6\nline7\nline8\nline9\nline10\nline11',
          tools: [],
          skills: [],
          subagents: [],
          cacheControl: null,
          planningError: null,
          frozenInvocation: null,
        }}
      />,
    )
    const preview = screen.getByRole('region', { name: /请求预览|Request preview/ })
    expect(preview).toHaveTextContent('line1')
    expect(preview).toHaveTextContent('line11')
    expect(preview.querySelector('.thread-system-prompt-body')).not.toBeNull()
    expect(listbox().parentElement).toHaveClass('thread-debug-col-events')
    expect(listbox().closest('.thread-events-shell')).not.toBeNull()
  })

  // 意图：选中历史 ASSISTANT 模型调用 Entry 时按需拉取「该次调用之前的请求」只读预览，
  // 拿到结果后就地替换详情列（而不是替换列表或触发任何写入）。
  it('requests and renders the on-demand historical request preview for the selected assistant entry', async () => {
    const user = userEvent.setup()
    const onRequest = vi.fn()
    const preview = {
      kind: 'HISTORICAL_REQUEST_PREVIEW' as const,
      providerType: 'anthropic',
      modelName: 'claude',
      bodyByteSize: 24,
      bodyJson: '{"reconstructed":true}',
      sourceHeadEntryId: 'head-1',
      generatedAt: 1789948800,
      notice: 'reconstructed under current definitions',
    }

    const { rerender } = render(
      <ThreadEventView
        events={[record('e1', { historicalPreviewEligible: true })]}
        selectedEventId="e1"
        onSelectedEventIdChange={vi.fn()}
        onRequestHistoricalPreview={onRequest}
      />,
    )

    await user.click(screen.getByTestId('historical-request-preview'))
    expect(onRequest).toHaveBeenCalledWith('e1')

    rerender(
      <ThreadEventView
        events={[record('e1', { historicalPreviewEligible: true })]}
        selectedEventId="e1"
        onSelectedEventIdChange={vi.fn()}
        onRequestHistoricalPreview={onRequest}
        historicalPreview={preview}
      />,
    )

    const inspector = screen.getByTestId('thread-debug-inspector')
    // 历史重放不能标成草稿预览，且事件详情触发的历史请求预览去掉标题与 ×，顶部保留紧凑「返回详情」动作
    expect(screen.queryByRole('heading', { level: 3 })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /关闭检查器/ })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '返回详情' })).toHaveClass('is-compact')
    expect(inspector.textContent).toContain('HISTORICAL_REQUEST_PREVIEW')
    expect(inspector.textContent).toContain('reconstructed under current definitions')
    expect(screen.getByTestId('preview-request-body')).toHaveTextContent('"reconstructed": true')
  })

  it('renders a pulse dot only for running rows and failed rows keep the danger class', () => {
    render(
      <Harness
        events={[
          record('e1', { status: 'running' }),
          record('e2', { status: 'failed' }),
          record('e3'),
        ]}
      />,
    )
    const options = screen.getAllByRole('option')
    expect(options[0]!.querySelector('.thread-event-pulse')).not.toBeNull()
    expect(options[1]!.querySelector('.thread-event-pulse')).toBeNull()
    expect(options[1]!.className).toContain('status-failed')
    expect(options[2]!.querySelector('.thread-event-pulse')).toBeNull()
  })

  it('selects a row on click and moves only with ArrowUp/Down after a selection exists', async () => {
    const user = userEvent.setup()
    render(<Harness events={[record('e1'), record('e2'), record('e3')]} />)
    await user.click(listbox())
    expect(selectedId()).toBeNull()
    await user.keyboard('{ArrowUp}')
    expect(selectedId()).toBeNull()

    fireEvent.click(screen.getByRole('option', { name: /Event e2/ }))
    expect(selectedId()).toBe('thread-event-e2')
    await user.keyboard('{ArrowUp}')
    expect(selectedId()).toBe('thread-event-e1')
    await user.keyboard('{ArrowDown}')
    expect(selectedId()).toBe('thread-event-e2')
    await user.keyboard('{ArrowDown}')
    expect(selectedId()).toBe('thread-event-e3')
    await user.keyboard('{ArrowDown}')
    expect(selectedId()).toBe('thread-event-e3')
    await user.keyboard('{Home}')
    expect(selectedId()).toBe('thread-event-e3')
    await user.keyboard('{PageUp}')
    expect(selectedId()).toBe('thread-event-e3')
  })

  it('does not change selection on hover', () => {
    render(<Harness events={[record('e1'), record('e2'), record('e3')]} />)
    fireEvent.click(screen.getByRole('option', { name: /Event e2/ }))
    expect(selectedId()).toBe('thread-event-e2')
    fireEvent.mouseMove(screen.getByRole('option', { name: /Event e1/ }))
    expect(selectedId()).toBe('thread-event-e2')
  })

  it('clears the selection on Escape only when a row is selected', async () => {
    const user = userEvent.setup()
    render(<Harness events={[record('e1'), record('e2')]} />)
    await user.click(listbox())
    await user.keyboard('{Escape}')
    expect(selectedId()).toBeNull()

    fireEvent.click(screen.getByRole('option', { name: /Event e1/ }))
    expect(selectedId()).toBe('thread-event-e1')
    await user.keyboard('{Escape}')
    expect(selectedId()).toBeNull()
  })

  it('clears the selection when the selected id disappears', () => {
    const first = render(<Harness events={[record('e1'), record('e2'), record('e3')]} />)
    fireEvent.click(screen.getByRole('option', { name: /Event e1/ }))
    expect(selectedId()).toBe('thread-event-e1')
    first.unmount()

    render(<Harness events={[record('e2'), record('e3')]} />)
    expect(selectedId()).toBeNull()
  })

  it('restores a saved scroll position on re-entry and sticks to bottom on first entry', () => {
    const events = Array.from({ length: 20 }, (_, index) => record(`e${index + 1}`))
    const scrollHeightSpy = vi.spyOn(HTMLElement.prototype, 'scrollHeight', 'get')
    const clientHeightSpy = vi.spyOn(HTMLElement.prototype, 'clientHeight', 'get')
    try {
      scrollHeightSpy.mockReturnValue(600)
      clientHeightSpy.mockReturnValue(200)

      const first = render(<Harness events={events} />)
      expect(listbox().scrollTop).toBe(600)
      first.unmount()

      const second = render(<Harness events={events} initialScrollTop={120} />)
      expect(listbox().scrollTop).toBe(120)
      expect(listbox().scrollTop).toBe(120)
      second.unmount()
    } finally {
      scrollHeightSpy.mockRestore()
      clientHeightSpy.mockRestore()
    }
  })

  it('accepts an external bodyRef and restores its saved scroll position', () => {
    const events = Array.from({ length: 20 }, (_, index) => record(`e${index + 1}`))
    const externalRef = { current: null as HTMLDivElement | null }
    const scrollHeightSpy = vi.spyOn(HTMLElement.prototype, 'scrollHeight', 'get')
    const clientHeightSpy = vi.spyOn(HTMLElement.prototype, 'clientHeight', 'get')
    try {
      scrollHeightSpy.mockReturnValue(600)
      clientHeightSpy.mockReturnValue(200)
      const view = render(
        <ThreadEventView
          events={events}
          selectedEventId={null}
          onSelectedEventIdChange={vi.fn()}
          bodyRef={externalRef}
          initialScrollTop={77}
        />,
      )
      expect(externalRef.current).toBe(listbox())
      expect(listbox().scrollTop).toBe(77)
      view.unmount()
      expect(externalRef.current).toBeNull()
    } finally {
      scrollHeightSpy.mockRestore()
      clientHeightSpy.mockRestore()
    }
  })

  it('shows an empty state when there are no events', () => {
    render(<Harness events={[]} />)
    expect(screen.getByText('暂无事件')).toBeInTheDocument()
    expect(listbox()).toBeInTheDocument()
  })

  describe('Responsive 3-zone layout and tab behavior', () => {
    const listeners = new Set<(width: number) => void>()
    const originalResizeObserver = global.ResizeObserver

    beforeEach(() => {
      listeners.clear()
      global.ResizeObserver = class MockResizeObserver implements ResizeObserver {
        callback: ResizeObserverCallback
        constructor(cb: ResizeObserverCallback) {
          this.callback = cb
        }
        observe(target: Element) {
          const fn = (width: number) => {
            this.callback([{ target, contentRect: { width } } as ResizeObserverEntry], this)
          }
          listeners.add(fn)
          // 初始宽模式
          fn(1400)
        }
        unobserve() {}
        disconnect() {
          listeners.clear()
        }
      }
    })

    afterEach(() => {
      global.ResizeObserver = originalResizeObserver
      listeners.clear()
    })

    function triggerResize(width: number) {
      act(() => {
        listeners.forEach((fn) => fn(width))
      })
    }

    function sampleDebugData(
      overrides: Partial<ThreadModelRequestDebugData> = {},
    ): ThreadModelRequestDebugData {
      return {
        kind: 'NEXT_REQUEST_PREVIEW',
        generatedAt: 1789948800,
        model: { modelName: 'MiniMax-M2.7', variant: 'default' },
        environmentName: 'dev-box',
        systemInstruction: 'You are an expert assistant.',
        tools: [
          {
            name: 'read',
            description: 'Read file',
            inputSchema: { type: 'object' },
            environmentSupport: 'ROUTED',
            provenance: 'builtin:read',
          },
        ],
        skills: [],
        subagents: [],
        cacheControl: null,
        planningError: null,
        frozenInvocation: null,
        ...overrides,
      }
    }

    function ResponsiveHarness({
      initialEvents = [record('e1', { title: 'First Event' }), record('e2', { title: 'Second Event' })],
      initialDebug = sampleDebugData(),
    }: {
      initialEvents?: ThreadEventRecord[]
      initialDebug?: ThreadModelRequestDebugData | null
    }) {
      const [events] = useState(initialEvents)
      const [selectedEventId, setSelectedEventId] = useState<string | null>(null)
      const [debugSelection, setDebugSelection] = useState<DebugInspectorSelection | null>(null)

      return (
        <div>
          <div data-testid="controls">
            <button type="button" onClick={() => triggerResize(800)}>Trigger Narrow</button>
            <button type="button" onClick={() => triggerResize(1400)}>Trigger Wide</button>
          </div>
          <ThreadEventView
            events={events}
            selectedEventId={selectedEventId}
            onSelectedEventIdChange={(id) => {
              if (id != null) {
                setDebugSelection(null)
              }
              setSelectedEventId(id)
            }}
            debug={initialDebug}
            debugSelection={debugSelection}
            onSelectInspector={(selection) => {
              if (selection != null) {
                setSelectedEventId(null)
              }
              setDebugSelection(selection)
            }}
          />
        </div>
      )
    }

    it('switches tabs in narrow mode and supports roving tabIndex with Arrow keys', async () => {
      const user = userEvent.setup()
      render(<ResponsiveHarness />)

      // 切换到窄容器模式 (< 1100px)
      await user.click(screen.getByRole('button', { name: 'Trigger Narrow' }))

      const previewTab = screen.getByRole('tab', { name: '请求预览' })
      const eventsTab = screen.getByRole('tab', { name: '事件' })
      const detailTab = screen.getByRole('tab', { name: '详情' })

      // 默认处于事件 tab，roving tabIndex: events 为 0，其余为 -1
      expect(eventsTab).toHaveAttribute('aria-selected', 'true')
      expect(eventsTab).toHaveAttribute('tabIndex', '0')
      expect(previewTab).toHaveAttribute('aria-selected', 'false')
      expect(previewTab).toHaveAttribute('tabIndex', '-1')
      expect(detailTab).toHaveAttribute('aria-selected', 'false')
      expect(detailTab).toHaveAttribute('tabIndex', '-1')

      // 测试键盘导航：在 eventsTab 按 ArrowRight 移动到 detailTab
      eventsTab.focus()
      await user.keyboard('{ArrowRight}')
      expect(detailTab).toHaveAttribute('aria-selected', 'true')
      expect(detailTab).toHaveAttribute('tabIndex', '0')
      expect(eventsTab).toHaveAttribute('tabIndex', '-1')
      expect(detailTab).toHaveFocus()

      // 按 Home 键跳到第一个 tab（请求预览）
      await user.keyboard('{Home}')
      expect(previewTab).toHaveAttribute('aria-selected', 'true')
      expect(previewTab).toHaveAttribute('tabIndex', '0')
      expect(previewTab).toHaveFocus()

      // 按 ArrowLeft 循环跳到最后一个 tab (详情)
      await user.keyboard('{ArrowLeft}')
      expect(detailTab).toHaveAttribute('aria-selected', 'true')
      expect(detailTab).toHaveFocus()

      // 按 End 键直接跳到最后一个 tab (详情)
      await user.keyboard('{End}')
      expect(detailTab).toHaveAttribute('aria-selected', 'true')
      expect(detailTab).toHaveFocus()

      // 内容展示
      expect(screen.getByText('You are an expert assistant.')).toBeInTheDocument()
    })

    it('automatically activates detail tab on event click and manages focus cleanly', async () => {
      const user = userEvent.setup()
      render(<ResponsiveHarness />)

      await user.click(screen.getByRole('button', { name: 'Trigger Narrow' }))

      const eventsTab = screen.getByRole('tab', { name: '事件' })
      const detailTab = screen.getByRole('tab', { name: '详情' })
      expect(eventsTab).toHaveAttribute('aria-selected', 'true')

      // 点击事件行
      const eventRow = screen.getByRole('option', { name: /First Event/ })
      await user.click(eventRow)

      // 自动切到详情页签并直接展示事件详情（无标题与 ×），焦点落到详情面板
      expect(detailTab).toHaveAttribute('aria-selected', 'true')
      expect(screen.queryByRole('heading', { level: 3 })).not.toBeInTheDocument()
      expect(screen.queryByRole('button', { name: /关闭事件详情/ })).not.toBeInTheDocument()
      const detailPanel = screen.getByLabelText('事件详情')
      expect(detailPanel).toHaveTextContent('e1')
      expect(detailPanel).toHaveFocus()

      // 按 Escape 局部关闭详情，并恢复焦点到事件列表
      await user.keyboard('{Escape}')
      expect(eventsTab).toHaveAttribute('aria-selected', 'true')
      expect(detailTab).toHaveAttribute('aria-selected', 'false')
    })

    it('focuses an asynchronous initial selection once without stealing roving tab focus', async () => {
      // 初选由父级 hook 异步传入，不能先聚焦隐藏列或被挂载 listbox 覆盖。
      const user = userEvent.setup()
      const view = (selectedEventId: string | null) => (
        <ThreadEventView
          events={[record('initial')]}
          selectedEventId={selectedEventId}
          onSelectedEventIdChange={vi.fn()}
        />
      )
      const { rerender } = render(view(null))
      triggerResize(800)
      rerender(view('initial'))
      expect(screen.getByRole('tab', { name: '详情' })).toHaveAttribute('aria-selected', 'true')
      expect(screen.getByLabelText('事件详情')).toHaveFocus()
      await user.click(screen.getByRole('tab', { name: '事件' }))
      await user.keyboard('{ArrowRight}')
      expect(screen.getByRole('tab', { name: '详情' })).toHaveFocus()
    })

    it('automatically activates detail tab on tool click and returns to preview on close', async () => {
      const user = userEvent.setup()
      render(<ResponsiveHarness />)

      await user.click(screen.getByRole('button', { name: 'Trigger Narrow' }))

      const previewTab = screen.getByRole('tab', { name: '请求预览' })
      const detailTab = screen.getByRole('tab', { name: '详情' })

      // 切换到预览
      await user.click(previewTab)
      expect(previewTab).toHaveAttribute('aria-selected', 'true')

      // 点击 Tool
      const toolBtn = screen.getByRole('button', { name: /工具 read|Tool read/ })
      await user.click(toolBtn)

      // 自动激活详情并显示 Inspector
      expect(detailTab).toHaveAttribute('aria-selected', 'true')
      expect(screen.getByTestId('thread-debug-inspector')).toHaveAttribute(
        'aria-label',
        'read',
      )

      // 关闭详情
      const closeBtn = screen.getByRole('button', { name: /关闭检查器|Close inspector/ })
      await user.click(closeBtn)

      // 来源是 preview，故返回 preview tab
      expect(previewTab).toHaveAttribute('aria-selected', 'true')
      expect(detailTab).toHaveAttribute('aria-selected', 'false')
    })

    it('waits for an external preview selection and returns to the preview tab after closing', async () => {
      // 异步检查记录来源/焦点，但加载或失败不提前切详情；关闭恢复到请求预览 tab。
      const user = userEvent.setup()
      const onSelectInspector = vi.fn()
      const debug = sampleDebugData({
        frozenInvocation: {
          kind: 'FROZEN_INVOCATION',
          generationId: 'generation-1',
          attempt: 1,
          requestJson: '{"model":"minimax"}',
        },
      })
      const view = (selection: DebugInspectorSelection | null) => (
        <ThreadEventView
          events={[]}
          selectedEventId={null}
          onSelectedEventIdChange={vi.fn()}
          debug={debug}
          debugSelection={selection}
          onSelectInspector={onSelectInspector}
        />
      )
      const { rerender } = render(view(null))
      triggerResize(800)
      const previewTab = screen.getByRole('tab', { name: '请求预览' })
      const detailTab = screen.getByRole('tab', { name: '详情' })
      await user.click(previewTab)
      const frozenTrigger = screen.getByRole('button', { name: '查看当前调用冻结的规范化 ProviderRequest，而非 HTTP 原始报文' })

      // 点击冻结调用触发器并由上级更新 selection。
      await user.click(frozenTrigger)
      rerender(view({
        type: 'preview',
        preview: {
          kind: 'HISTORICAL_REQUEST_PREVIEW',
          providerType: 'OPENAI',
          modelName: 'MiniMax',
          bodyByteSize: 19,
          bodyJson: '{"prompt":"draft"}',
          sourceHeadEntryId: null,
          generatedAt: 1790488800,
        },
      }))
      expect(detailTab).toHaveAttribute('aria-selected', 'true')
      expect(screen.getByTestId('preview-request-body')).toHaveTextContent('draft')
      await user.click(screen.getByRole('button', { name: /关闭检查器|Close inspector/ }))
      expect(onSelectInspector).toHaveBeenCalledWith(null)
      rerender(view(null))
      expect(previewTab).toHaveAttribute('aria-selected', 'true')
      expect(detailTab).toHaveAttribute('aria-selected', 'false')
      await waitFor(() => expect(frozenTrigger).toHaveFocus())
    })

    it('automatically activates detail tab on subagent chip click and restores focus on Escape', async () => {
      const user = userEvent.setup()
      render(
        <ResponsiveHarness
          initialDebug={sampleDebugData({
            subagents: [
              {
                name: 'Explorer',
                description: 'Read-only exploration subagent',
                tools: ['read'],
                skills: [{ packageName: 'dev-tools', name: 'dev' }],
                subagents: ['helper'],
                configuration: { tools: ['read'] },
              },
            ],
          })}
        />,
      )

      await user.click(screen.getByRole('button', { name: 'Trigger Narrow' }))

      const previewTab = screen.getByRole('tab', { name: '请求预览' })
      const detailTab = screen.getByRole('tab', { name: '详情' })

      await user.click(previewTab)
      expect(previewTab).toHaveAttribute('aria-selected', 'true')

      // 点击 Subagent 按钮
      const subagentBtn = screen.getByRole('button', { name: '子 Agent Explorer' })
      await user.click(subagentBtn)

      // 自动激活详情并显示 Subagent Inspector
      expect(detailTab).toHaveAttribute('aria-selected', 'true')
      const inspector = screen.getByTestId('thread-debug-inspector')
      expect(inspector).toHaveAttribute('aria-label', 'Explorer')
      expect(screen.getByRole('heading', { level: 3, name: 'Explorer' })).toBeInTheDocument()
      expect(screen.getByText('Read-only exploration subagent')).toBeInTheDocument()

      // 按 Escape 局部关闭详情
      await user.keyboard('{Escape}')
      expect(previewTab).toHaveAttribute('aria-selected', 'true')
      expect(detailTab).toHaveAttribute('aria-selected', 'false')
    })

    it('automatically activates detail tab on cache chip click and restores focus on Escape', async () => {
      const user = userEvent.setup()
      render(
        <ResponsiveHarness
          initialDebug={sampleDebugData({
            cacheControl: {
              retention: 'SHORT',
              key: 'key-1',
            },
          })}
        />,
      )

      await user.click(screen.getByRole('button', { name: 'Trigger Narrow' }))

      const previewTab = screen.getByRole('tab', { name: '请求预览' })
      const detailTab = screen.getByRole('tab', { name: '详情' })

      await user.click(previewTab)

      // 点击 Cache 按钮
      const cacheBtn = screen.getByRole('button', { name: /缓存 短期 · SHORT · key-1/ })
      await user.click(cacheBtn)

      expect(detailTab).toHaveAttribute('aria-selected', 'true')
      const inspector = screen.getByTestId('thread-debug-inspector')
      expect(inspector).toHaveAttribute('aria-label', '缓存策略')
      expect(screen.getByRole('heading', { level: 3, name: '缓存策略' })).toBeInTheDocument()
      expect(screen.getByText('SHORT')).toBeInTheDocument()

      // 按 Escape 局部关闭详情
      await user.keyboard('{Escape}')
      expect(previewTab).toHaveAttribute('aria-selected', 'true')
      expect(detailTab).toHaveAttribute('aria-selected', 'false')
    })

    it('preserves selection state across narrow and wide transitions', async () => {
      const user = userEvent.setup()
      render(<ResponsiveHarness />)

      // 初始宽模式下选择 Second Event：直接展示细节且无标题/关闭按钮
      await user.click(screen.getByRole('option', { name: /Second Event/ }))
      expect(screen.queryByRole('heading', { level: 3 })).not.toBeInTheDocument()
      expect(screen.getByLabelText('事件详情')).toHaveTextContent('e2')

      // 缩窄为 800px
      await user.click(screen.getByRole('button', { name: 'Trigger Narrow' }))

      const shell = screen.getByRole('listbox', { name: '事件' }).closest('.thread-events-shell')
      expect(shell).toHaveAttribute('data-layout', 'narrow')
      const detailTab = screen.getByRole('tab', { name: '详情' })
      expect(detailTab).toHaveAttribute('aria-selected', 'true')
      expect(screen.getByLabelText('事件详情')).toHaveTextContent('e2')

      // 再拉宽为 1400px
      await user.click(screen.getByRole('button', { name: 'Trigger Wide' }))
      expect(shell).toHaveAttribute('data-layout', 'wide')
      // 宽模式三列同时展示且 Second Event 仍为选中状态
      expect(screen.getByLabelText('事件详情')).toHaveTextContent('e2')
      expect(screen.getByText('You are an expert assistant.')).toBeInTheDocument()
    })

    it('isolates IDs across multiple pane instances to prevent ID collision in split views', () => {
      render(
        <div>
          <div data-testid="pane-1">
            <ThreadEventView
              events={[record('e1')]}
              selectedEventId={null}
              onSelectedEventIdChange={vi.fn()}
            />
          </div>
          <div data-testid="pane-2">
            <ThreadEventView
              events={[record('e1')]}
              selectedEventId={null}
              onSelectedEventIdChange={vi.fn()}
            />
          </div>
        </div>,
      )

      const pane1Options = screen.getByTestId('pane-1').querySelectorAll('[role="option"]')
      const pane2Options = screen.getByTestId('pane-2').querySelectorAll('[role="option"]')

      expect(pane1Options).toHaveLength(1)
      expect(pane2Options).toHaveLength(1)

      const id1 = pane1Options[0]!.id
      const id2 = pane2Options[0]!.id

      // 验证两者 ID 互不相同（包含各自独立的 useId 前缀）
      expect(id1).not.toBe(id2)
      expect(id1).toContain('-event-e1')
      expect(id2).toContain('-event-e1')
    })

    it('renders clean placeholder in wide mode when no event or inspector is selected', () => {
      render(<ResponsiveHarness />)
      expect(screen.getByTestId('thread-debug-placeholder')).toHaveTextContent('未选择任何事件或检查项')
    })

    it('displays events normally when debug data is not loaded or null', () => {
      render(<ResponsiveHarness initialDebug={null} />)
      expect(screen.getByRole('option', { name: /First Event/ })).toBeInTheDocument()
      expect(screen.getByRole('option', { name: /Second Event/ })).toBeInTheDocument()
      expect(screen.getByText('暂无请求预览数据')).toBeInTheDocument()
    })

    it('formats invalid or missing timestamps gracefully', () => {
      render(
        <ResponsiveHarness
          initialEvents={[
            record('e-inv-1', { title: 'Invalid Date', createdAt: Number.NaN }),
            record('e-inv-2', { title: 'Missing Date', createdAt: undefined as unknown as number }),
          ]}
        />,
      )
      const times = screen.getAllByText('-')
      expect(times).toHaveLength(2)
    })

    it('handles container Escape key without selection safely', async () => {
      const user = userEvent.setup()
      render(<ResponsiveHarness />)
      // 在宽屏无选中的状态下按 Escape
      await user.keyboard('{Escape}')
      expect(screen.getByTestId('thread-debug-placeholder')).toBeInTheDocument()
    })

    it('keeps listbox focused when clicking events in wide mode allowing arrow navigation', async () => {
      const user = userEvent.setup()
      render(<ResponsiveHarness />)
      const listbox = screen.getByRole('listbox', { name: '事件' })
      const firstEvent = screen.getByRole('option', { name: /First Event/ })
      await user.click(firstEvent)

      // 宽屏点击事件后焦点仍停留在 listbox，不被详情抢焦
      expect(listbox).toHaveFocus()
      // 可以继续按 ArrowDown 键直接导航
      await user.keyboard('{ArrowDown}')
      expect(screen.getByLabelText('事件详情')).toHaveTextContent('e2')
    })

    it('supports direct ThreadEventDetail rendering, autoFocus, and Escape handling', async () => {
      const user = userEvent.setup()
      const onClose = vi.fn()
      const { rerender } = render(
        <ThreadEventDetail
          record={record('e-test', {
            title: 'Detail Test',
            details: [{ label: 'Key', value: 'Value' }],
            rawJson: '{"foo":"bar"}',
          })}
          onClose={onClose}
          autoFocusPanel={true}
        />,
      )

      const panel = screen.getByLabelText('事件详情')
      expect(panel).toHaveFocus()

      // 验证 composing 状态下按 Escape 不触发 onClose
      fireEvent.keyDown(panel, { key: 'Escape', isComposing: true })
      expect(onClose).not.toHaveBeenCalled()

      // 正常按 Escape 触发关闭
      await user.keyboard('{Escape}')
      expect(onClose).toHaveBeenCalledTimes(1)

      // autoFocusPanel = false 时不自动聚焦详情面板
      rerender(
        <ThreadEventDetail
          record={record('e-test-2', { title: 'No AutoFocus' })}
          onClose={onClose}
          autoFocusPanel={false}
        />,
      )
    })

    it('returns from event-triggered historical preview to event detail on back click or Escape in narrow and wide modes', async () => {
      const user = userEvent.setup()
      const onDismiss = vi.fn()
      function PreviewReturnHarness() {
        const [selectedEventId, setSelectedEventId] = useState<string | null>(null)
        const [preview, setPreview] = useState<{
          kind: 'HISTORICAL_REQUEST_PREVIEW'
          providerType: string
          modelName: string
          bodyByteSize: number
          bodyJson: string
          sourceHeadEntryId: string | null
          generatedAt: number
        } | null>(null)
        return (
          <div>
            <button type="button" onClick={() => triggerResize(800)}>Trigger Narrow</button>
            <ThreadEventView
              events={[record('e-hist', { title: 'ASSISTANT', historicalPreviewEligible: true })]}
              selectedEventId={selectedEventId}
              onSelectedEventIdChange={setSelectedEventId}
              historicalPreview={preview}
              onRequestHistoricalPreview={() => setPreview({
                kind: 'HISTORICAL_REQUEST_PREVIEW',
                providerType: 'OPENAI',
                modelName: 'MiniMax',
                bodyByteSize: 18,
                bodyJson: '{"msg":"hist"}',
                sourceHeadEntryId: null,
                generatedAt: 1790488800,
              })}
              onDismissHistoricalPreview={() => {
                onDismiss()
                setPreview(null)
              }}
            />
          </div>
        )
      }

      render(<PreviewReturnHarness />)
      await user.click(screen.getByRole('button', { name: 'Trigger Narrow' }))
      await user.click(screen.getByRole('option', { name: /ASSISTANT/ }))
      // 选中事件行会自动触发一次清历史预览，重置计数后再验证返回/Escape 行为
      onDismiss.mockClear()
      await user.click(screen.getByTestId('historical-request-preview'))

      const backBtn = screen.getByRole('button', { name: '返回详情' })
      expect(backBtn).toHaveClass('is-compact')
      expect(backBtn).toHaveFocus()
      expect(screen.queryByRole('heading', { level: 3 })).not.toBeInTheDocument()
      expect(screen.queryByRole('button', { name: /关闭检查器/ })).not.toBeInTheDocument()

      await user.click(backBtn)
      expect(onDismiss).toHaveBeenCalledTimes(1)
      expect(screen.getByRole('tab', { name: '详情' })).toHaveAttribute('aria-selected', 'true')
      expect(screen.getByTestId('historical-request-preview')).toHaveFocus()

      // 再次打开并用 Escape 局部关闭回到详情，再按 Escape 才关闭详情回到事件列
      await user.click(screen.getByTestId('historical-request-preview'))
      await user.keyboard('{Escape}')
      expect(onDismiss).toHaveBeenCalledTimes(2)
      expect(screen.getByRole('tab', { name: '详情' })).toHaveAttribute('aria-selected', 'true')
      expect(screen.getByTestId('historical-request-preview')).toHaveFocus()

      await user.keyboard('{Escape}')
      expect(screen.getByRole('tab', { name: '事件' })).toHaveAttribute('aria-selected', 'true')
    })

    it('verifies localized tablist aria-label and tab names under zh-CN and en-US', async () => {
      const user = userEvent.setup()
      const { unmount } = render(<ResponsiveHarness />)

      await user.click(screen.getByRole('button', { name: 'Trigger Narrow' }))

      // zh-CN 下
      expect(screen.getByRole('tablist', { name: '调试视图' })).toBeInTheDocument()
      expect(screen.getByRole('tab', { name: '请求预览' })).toBeInTheDocument()
      expect(screen.getByRole('tab', { name: '事件' })).toBeInTheDocument()
      expect(screen.getByRole('tab', { name: '详情' })).toBeInTheDocument()

      unmount()

      // 切换到 en-US
      setLocale('en-US')
      render(<ResponsiveHarness />)
      await user.click(screen.getByRole('button', { name: 'Trigger Narrow' }))

      expect(screen.getByRole('tablist', { name: 'Debug views' })).toBeInTheDocument()
      expect(screen.getByRole('tab', { name: 'Request Preview' })).toBeInTheDocument()
      expect(screen.getByRole('tab', { name: 'Events' })).toBeInTheDocument()
      expect(screen.getByRole('tab', { name: 'Detail' })).toBeInTheDocument()

      // 切回 zh-CN
      setLocale('zh-CN')
    })

    it('displays provider request preview in wide 3rd column and automatically activates detail tab in narrow mode', async () => {
      // 测试意图：验证当 debugSelection 传入 preview 类型时，宽模式在第三列详情区展示请求预览与代码块；
      // 在窄屏模式下自动切换 activeTab 至「详情」tabpanel。
      const mockPreview = {
        kind: 'HISTORICAL_REQUEST_PREVIEW' as const,
        providerType: 'OPENAI',
        modelName: 'MiniMax',
        bodyByteSize: 88,
        bodyJson: '{"prompt":"hello responsive preview"}',
        sourceHeadEntryId: null,
        generatedAt: 1790488800,
      }

      function PreviewResponsiveHarness() {
        const [debugSelection, setDebugSelection] = useState<DebugInspectorSelection | null>(null)
        return (
          <div>
            <div data-testid="controls">
              <button type="button" onClick={() => triggerResize(800)}>Trigger Narrow</button>
              <button type="button" onClick={() => triggerResize(1400)}>Trigger Wide</button>
              <button type="button" onClick={() => setDebugSelection({ type: 'preview', preview: mockPreview })}>
                Set Preview
              </button>
            </div>
            <ThreadEventView
              events={[record('e1')]}
              selectedEventId={null}
              onSelectedEventIdChange={vi.fn()}
              debugSelection={debugSelection}
              onSelectInspector={setDebugSelection}
            />
          </div>
        )
      }

      const user = userEvent.setup()
      render(<PreviewResponsiveHarness />)

      // 宽模式下设置 preview
      await user.click(screen.getByRole('button', { name: 'Set Preview' }))
      expect(screen.getByRole('heading', { level: 3, name: '历史请求预览' })).toBeInTheDocument()
      expect(screen.getByTestId('preview-request-body')).toHaveTextContent('hello responsive preview')

      // 切到窄模式：自动切到详情页签
      await user.click(screen.getByRole('button', { name: 'Trigger Narrow' }))
      expect(screen.getByRole('tab', { name: '详情', selected: true })).toBeInTheDocument()
      expect(screen.getByTestId('preview-request-body')).toBeInTheDocument()
    })
  })
})
it('distinguishes request loading and read errors from an empty projection', () => {
  const { rerender } = render(
    <ThreadEventView events={[]} selectedEventId={null} onSelectedEventIdChange={vi.fn()} debugLoading />,
  )
  expect(screen.getByTestId('thread-debug-preview-loading')).toHaveTextContent('正在加载请求预览')
  expect(screen.queryByText('暂无请求预览数据')).toBeNull()
  rerender(
    <ThreadEventView events={[]} selectedEventId={null} onSelectedEventIdChange={vi.fn()} debugError="请求预览加载失败" />,
  )
  expect(screen.getByRole('alert')).toHaveTextContent('请求预览加载失败')
  expect(screen.queryByText('暂无请求预览数据')).toBeNull()
})
