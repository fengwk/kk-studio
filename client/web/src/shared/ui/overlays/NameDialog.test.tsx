import { fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { NameDialog } from './NameDialog'

describe('NameDialog', () => {
  beforeEach(() => setLocale('en-US'))

  it('requires a name and submits the trimmed value', async () => {
    const user = userEvent.setup()
    const onConfirm = vi.fn()
    render(<NameDialog title="命名" onConfirm={onConfirm} onCancel={vi.fn()} />)
    await user.click(screen.getByRole('button', { name: 'Confirm' }))
    expect(screen.getByRole('alert')).toHaveTextContent('Enter a name.')
    await user.type(screen.getByRole('textbox', { name: 'Name' }), '  新空间  ')
    await user.click(screen.getByRole('button', { name: 'Confirm' }))
    expect(onConfirm).toHaveBeenCalledWith('新空间')
  })

  it('keeps a pending submission read-only and ignores a second submit', async () => {
    const user = userEvent.setup()
    let fail!: (reason: Error) => void
    const onConfirm = vi.fn(() => new Promise<void>((_, reject) => { fail = reject }))
    render(<NameDialog title="Rename" initialName="Plan" onConfirm={onConfirm} onCancel={vi.fn()} />)
    const name = screen.getByRole('textbox', { name: 'Name' })
    await user.click(screen.getByRole('button', { name: 'Confirm' }))
    expect(name).toHaveAttribute('readonly')
    fireEvent.submit(name.closest('form')!)
    expect(onConfirm).toHaveBeenCalledTimes(1)
    fail(new Error('Could not save'))
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not save')
    expect(name).not.toHaveAttribute('readonly')
  })

  it('allows explicit cancellation but not edits in retry-only mode', async () => {
    const user = userEvent.setup()
    const cancel = vi.fn()
    const confirm = vi.fn()
    render(<NameDialog title="Create" headerIcon={<span data-testid="header-icon" aria-hidden="true">◇</span>}
      initialName="Plan" retryOnly onConfirm={confirm} onCancel={cancel} />)
    expect(screen.getByTestId('header-icon')).toBeVisible()
    expect(screen.getByRole('textbox', { name: 'Name' })).toHaveAttribute('readonly')
    await user.keyboard('{Escape}')
    expect(cancel).not.toHaveBeenCalled()
    await user.click(screen.getByRole('button', { name: 'Cancel' }))
    expect(cancel).toHaveBeenCalledOnce()
    expect(confirm).not.toHaveBeenCalled()
  })

  it('shows custom validation errors and cancels', async () => {
    const user = userEvent.setup()
    const onCancel = vi.fn()
    render(<NameDialog title="命名" validate={(name) => name === 'bad' ? '名称不可用' : undefined} onConfirm={vi.fn()} onCancel={onCancel} />)
    await user.type(screen.getByRole('textbox', { name: 'Name' }), 'bad')
    await user.click(screen.getByRole('button', { name: 'Confirm' }))
    expect(screen.getByRole('alert')).toHaveTextContent('名称不可用')
    await user.click(screen.getByRole('button', { name: 'Cancel' }))
    expect(onCancel).toHaveBeenCalledOnce()
  })

  // 意图：打开弹窗时仅全选一次初始名称；后续重新聚焦不得覆盖用户的光标位置。
  it('selects initial text once on mount without wiping selection on subsequent focus', () => {
    render(<NameDialog title="Rename" initialName="Planning" onConfirm={vi.fn()} onCancel={vi.fn()} />)
    const input = screen.getByRole('textbox', { name: 'Name' }) as HTMLInputElement
    expect(input.selectionStart).toBe(0)
    expect(input.selectionEnd).toBe('Planning'.length)

    input.setSelectionRange(3, 3)
    fireEvent.blur(input)
    fireEvent.focus(input)
    expect(input.selectionStart).toBe(3)
    expect(input.selectionEnd).toBe(3)
  })

  // 意图：中文输入法组字期间按 Enter 只能确认候选词，不能提前提交重命名表单。
  it('blocks Enter keydown during IME composition and submits on real Enter', async () => {
    const onConfirm = vi.fn()
    render(<NameDialog title="Rename" initialName="规划" onConfirm={onConfirm} onCancel={vi.fn()} />)
    const input = screen.getByRole('textbox', { name: 'Name' })

    const composing = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true, isComposing: true })
    input.dispatchEvent(composing)
    expect(composing.defaultPrevented).toBe(true)

    const keyCode229 = new KeyboardEvent('keydown', { key: 'Enter', keyCode: 229, bubbles: true, cancelable: true })
    input.dispatchEvent(keyCode229)
    expect(keyCode229.defaultPrevented).toBe(true)
    expect(onConfirm).not.toHaveBeenCalled()

    const normal = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true })
    input.dispatchEvent(normal)
    expect(normal.defaultPrevented).toBe(false)
    const user = userEvent.setup()
    await user.click(input)
    await user.keyboard('{Enter}')
    expect(onConfirm).toHaveBeenCalledExactlyOnceWith('规划')
  })
})
