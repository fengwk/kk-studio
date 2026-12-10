import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'
import { ApiError } from '@/shared/api/client'
import { setLocale } from '@/shared/i18n'
import { SpaceNameDialog } from './SpaceNameDialog'

it('preserves the edited name on conflict or request failure, and closes only after a successful save', async () => {
  setLocale('en-US')
  const user = userEvent.setup()
  const close = vi.fn()
  const save = vi.fn().mockRejectedValueOnce(new ApiError('Version mismatch', 409, 'version_conflict'))
    .mockRejectedValueOnce(new Error('Transport unavailable')).mockResolvedValueOnce(undefined)
  render(<SpaceNameDialog initialName="Original" close={close} save={save} />)
  const name = screen.getByRole('textbox', { name: 'Name' })
  await user.clear(name)
  await user.type(name, 'Updated')
  for (const message of ['The space changed. Review and try again.', 'Request failed']) {
    await user.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(message)
    expect(name).toHaveValue('Updated')
    expect(close).not.toHaveBeenCalled()
  }
  await user.click(screen.getByRole('button', { name: 'Save' }))
  expect(save).toHaveBeenLastCalledWith('Updated')
  expect(close).toHaveBeenCalledOnce()
})
