import { fireEvent, render, screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import { ApplicationContributionsProvider } from '@/platform/extensions/ApplicationContributionsContext'
import { OverlayHost } from '@/platform/workbench/WorkbenchSlots'
import { composeApplicationContributions } from './application-contributions'

it('keeps same-id dialog and overlay state separate', () => {
  const dialog = { id: 'shared', component: () => <input aria-label="dialog" /> }
  const overlay = { id: 'shared', component: () => <input aria-label="overlay" /> }
  const host = (dialogs: typeof dialog[]) => (
    <ApplicationContributionsProvider contributions={composeApplicationContributions([{ id: 'test', dialogs, overlays: [overlay] }])}>
      <OverlayHost />
    </ApplicationContributionsProvider>
  )
  const error = vi.spyOn(console, 'error')
  try {
    const view = render(host([dialog]))
    fireEvent.change(screen.getByLabelText('dialog'), { target: { value: 'first' } })
    fireEvent.change(screen.getByLabelText('overlay'), { target: { value: 'second' } })
    view.rerender(host([]))
    expect(screen.queryByLabelText('dialog')).toBeNull()
    expect(screen.getByLabelText('overlay')).toHaveValue('second')
    expect(error).not.toHaveBeenCalled()
  } finally {
    error.mockRestore()
  }
})
