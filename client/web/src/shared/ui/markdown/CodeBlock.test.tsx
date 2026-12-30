import { act, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  CodeBlock,
  CopyButton,
  CopyableShell,
} from '@/shared/ui/markdown/CodeBlock'

const clipboardDescriptor = Object.getOwnPropertyDescriptor(navigator, 'clipboard')
const execCommandDescriptor = Object.getOwnPropertyDescriptor(document, 'execCommand')

afterEach(() => {
  restoreProperty(navigator, 'clipboard', clipboardDescriptor)
  restoreProperty(document, 'execCommand', execCommandDescriptor)
  vi.useRealTimers()
})

describe('CodeBlock copy behavior', () => {
  it('copies through the Clipboard API, stops bubbling, and resets the success state', async () => {
    // 成功复制只更新按钮自身状态，1500ms 后恢复原标签。
    vi.useFakeTimers()
    const writeText = vi.fn().mockResolvedValue(undefined)
    setClipboard({ writeText })
    const parentClick = vi.fn()
    render(
      <div onClick={parentClick}>
        <CopyButton source="const value = 1" />
      </div>,
    )

    fireEvent.click(screen.getByRole('button', { name: '复制' }))
    await flushPromises()

    expect(writeText).toHaveBeenCalledWith('const value = 1')
    expect(parentClick).not.toHaveBeenCalled()
    expect(screen.getByRole('button', { name: '已复制' })).toBeInTheDocument()

    act(() => {
      vi.advanceTimersByTime(1500)
    })
    expect(screen.getByRole('button', { name: '复制' })).toBeInTheDocument()
  })

  it('restarts the reset timer on repeated copy and clears it on unmount', async () => {
    // 最近一次成功复制独占 reset timer，避免旧 timer 提前清除状态；卸载时不遗留任务。
    vi.useFakeTimers()
    setClipboard({ writeText: vi.fn().mockResolvedValue(undefined) })
    const view = render(<CopyButton source="repeat" />)
    const button = screen.getByRole('button', { name: '复制' })

    fireEvent.click(button)
    await flushPromises()
    act(() => {
      vi.advanceTimersByTime(1000)
    })
    fireEvent.click(screen.getByRole('button', { name: '已复制' }))
    await flushPromises()
    act(() => {
      vi.advanceTimersByTime(500)
    })
    expect(screen.getByRole('button', { name: '已复制' })).toBeInTheDocument()

    view.unmount()
    expect(vi.getTimerCount()).toBe(0)
  })

  it('falls back to a temporary textarea when Clipboard API rejects', async () => {
    // Clipboard 权限失败时使用 execCommand，并且无论结果如何都清理临时 textarea。
    const writeText = vi.fn().mockRejectedValue(new Error('denied'))
    const execCommand = vi.fn().mockReturnValue(true)
    setClipboard({ writeText })
    setExecCommand(execCommand)
    render(<CopyButton source="fallback text" />)

    fireEvent.click(screen.getByRole('button', { name: '复制' }))
    await screen.findByRole('button', { name: '已复制' })

    expect(execCommand).toHaveBeenCalledWith('copy')
    expect(document.body.querySelector('textarea')).toBeNull()
  })

  it('shows a failure state that recovers when fallback returns false', async () => {
    // 浏览器两种复制路径都失败时按钮自身给出短暂失败提示。
    vi.useFakeTimers()
    setClipboard(undefined)
    setExecCommand(vi.fn().mockReturnValue(false))
    render(<CopyButton source="not copied" />)

    fireEvent.click(screen.getByRole('button', { name: '复制' }))
    await flushPromises()

    expect(screen.getByRole('button', { name: '复制失败' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '已复制' })).not.toBeInTheDocument()
    expect(document.body.querySelector('textarea')).toBeNull()
    act(() => {
      vi.advanceTimersByTime(3000)
    })
    expect(screen.getByRole('button', { name: '复制' })).toBeInTheDocument()
  })

  it('cleans the fallback textarea and shows failure when execCommand throws', async () => {
    // execCommand 异常也必须走 finally 清理 DOM，并显示失败状态。
    setClipboard(undefined)
    setExecCommand(vi.fn(() => {
      throw new Error('unsupported')
    }))
    render(<CopyButton source="throwing fallback" />)

    fireEvent.click(screen.getByRole('button', { name: '复制' }))
    await flushPromises()

    expect(await screen.findByRole('button', { name: '复制失败' })).toBeInTheDocument()
    expect(document.body.querySelector('textarea')).toBeNull()
  })

  it('uses explicit copy labels and renders the code shell contract', () => {
    // 外壳允许调用方覆盖 copy label，CodeBlock 保持 pre/code 结构和 className。
    render(
      <>
        <CopyableShell source="diagram" copyLabel="复制图表">
          <span>diagram body</span>
        </CopyableShell>
        <CodeBlock source="answer" className="language-ts">
          answer
        </CodeBlock>
      </>,
    )

    expect(screen.getByRole('button', { name: '复制图表' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '复制代码' })).toBeInTheDocument()
    expect(screen.getByText('answer')).toHaveClass('language-ts')
    expect(screen.getByText('answer').parentElement?.tagName).toBe('PRE')
  })

  it('honors disabled and locks pending copies without showing premature success', async () => {
    let resolve!: () => void
    const writeText = vi.fn(() => new Promise<void>((done) => { resolve = done }))
    setClipboard({ writeText })
    const view = render(<CopyButton source="pending" disabled />)
    fireEvent.click(screen.getByRole('button'))
    expect(writeText).not.toHaveBeenCalled()
    view.rerender(<CopyButton source="pending" />)
    fireEvent.click(screen.getByRole('button'))
    fireEvent.click(screen.getByRole('button'))
    expect(writeText).toHaveBeenCalledTimes(1)
    expect(screen.getByRole('button', { name: '复制' })).toBeDisabled()
    await act(async () => resolve())
    expect(screen.getByRole('button', { name: '已复制' })).toBeEnabled()
  })

  it.each([true, false])('isolates pending copies across source changes (success=%s)', async (success) => {
    let finishOld!: () => void
    let finishNew!: () => void
    const writeText = vi.fn()
      .mockImplementationOnce(() => new Promise<void>((resolve, reject) => {
        finishOld = success ? resolve : () => reject(new Error('denied'))
      }))
      .mockImplementationOnce(() => new Promise<void>((resolve) => { finishNew = resolve }))
    const fallback = vi.fn().mockReturnValue(false)
    setClipboard({ writeText })
    setExecCommand(fallback)
    const view = render(<CopyButton source="old" />)
    const button = screen.getByRole('button')
    fireEvent.click(button)
    view.rerender(<CopyButton source="new" />)
    expect(button).toBeEnabled()
    fireEvent.click(button)
    await act(async () => finishOld())
    expect(fallback).not.toHaveBeenCalled()
    expect(button).toHaveAccessibleName('复制')
    expect(button).toBeDisabled()
    fireEvent.click(button)
    expect(writeText.mock.calls).toEqual([['old'], ['new']])
    await act(async () => finishNew())
    expect(button).toHaveAccessibleName('已复制')
    view.rerender(<CopyButton source="next" />)
    expect(button).toHaveAccessibleName('复制')
  })

  it('shows failure after a previous success, clears stale failure on retry and leaves no fallback DOM', async () => {
    const writeText = vi.fn().mockResolvedValueOnce(undefined).mockRejectedValueOnce(new Error('denied')).mockResolvedValueOnce(undefined)
    setClipboard({ writeText })
    setExecCommand(vi.fn().mockReturnValue(false))
    render(<CopyButton source="retry" />)
    fireEvent.click(screen.getByRole('button'))
    await flushPromises()
    expect(screen.getByRole('button')).toHaveAccessibleName('已复制')
    fireEvent.click(screen.getByRole('button'))
    expect(screen.getByRole('button')).toHaveAccessibleName('复制')
    await flushPromises()
    expect(screen.getByRole('button')).toHaveAccessibleName('复制失败')
    expect(document.body.querySelector('textarea')).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: '复制失败' }))
    await flushPromises()
    expect(screen.getByRole('button')).toHaveAccessibleName('已复制')
  })

  it.each([true, false])('does not schedule timers after pending copy unmount (success=%s)', async (success) => {
    vi.useFakeTimers()
    let complete!: () => void
    setClipboard({ writeText: () => new Promise<void>((resolve, reject) => {
      complete = success ? resolve : () => reject(new Error('denied'))
    }) })
    setExecCommand(vi.fn().mockReturnValue(false))
    const view = render(<CopyButton source="unmounted" />)
    fireEvent.click(screen.getByRole('button'))
    view.unmount()
    await act(async () => complete())
    expect(vi.getTimerCount()).toBe(0)
    expect(document.body.querySelector('textarea')).toBeNull()
  })
})

function setClipboard(value: { writeText: (text: string) => Promise<void> } | undefined) {
  Object.defineProperty(navigator, 'clipboard', {
    configurable: true,
    value,
  })
}

function setExecCommand(value: (commandId: string) => boolean) {
  Object.defineProperty(document, 'execCommand', {
    configurable: true,
    value,
  })
}

async function flushPromises() {
  await act(async () => {
    await Promise.resolve()
    await Promise.resolve()
  })
}

function restoreProperty(
  target: object,
  key: PropertyKey,
  descriptor: PropertyDescriptor | undefined,
) {
  if (descriptor) {
    Object.defineProperty(target, key, descriptor)
  } else {
    Reflect.deleteProperty(target, key)
  }
}
