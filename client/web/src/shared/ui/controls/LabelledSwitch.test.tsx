import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'
import { LabelledSwitch } from './LabelledSwitch'

it('toggles once from the visible label and exposes the contextual switch name', async () => {
  const user = userEvent.setup()
  const onChange = vi.fn()
  render(<LabelledSwitch label="Enabled" accessibleName="Enable search" checked={false} onChange={onChange} />)
  expect(screen.getByRole('switch', { name: 'Enable search' })).not.toBeChecked()
  await user.click(screen.getByText('Enabled'))
  expect(onChange).toHaveBeenCalledExactlyOnceWith(true)
})
