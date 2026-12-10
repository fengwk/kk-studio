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
})
