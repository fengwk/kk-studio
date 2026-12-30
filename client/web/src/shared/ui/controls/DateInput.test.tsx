import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'
import { DateInput } from './DateInput'

it.each([false, true])('Delete clears only optional dates (required=%s)', async (required) => {
  const user = userEvent.setup()
  const onChange = vi.fn()
  render(<DateInput value="2026-01-15" required={required} onChange={onChange} />)
  const trigger = screen.getByRole('button')
  await user.tab()
  await user.keyboard('{Enter}')
  expect(screen.getByRole('grid')).toBeInTheDocument()
  await user.keyboard('{Delete}')
  if (required) {
    expect(onChange).not.toHaveBeenCalled()
    expect(screen.getByRole('grid')).toBeInTheDocument()
  } else {
    expect(onChange).toHaveBeenCalledExactlyOnceWith('')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(trigger).toHaveFocus()
  }
})
