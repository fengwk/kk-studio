import { fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router'
import { expect, it, vi } from 'vitest'
import { PlacementField } from './PlacementField'
import type { PlacementChoices } from './useSpacePlacementOptions'

function Destination() {
  const { pathname, state } = useLocation()
  return <output>{pathname} from {state.from}</output>
}

it.each(['agent', 'environment'] as const)('offers %s setup only for confirmed emptiness and preserves the return location', kind => {
  const from = '/spaces/home?pane=2#thread'
  const change = vi.fn()
  const field = (choices: PlacementChoices) => <MemoryRouter initialEntries={[from]}>
    <Routes>
      <Route path="/spaces/home" element={<PlacementField kind={kind} value="" choices={choices} onChange={change} />} />
      <Route path="/settings/:section" element={<Destination />} />
    </Routes>
  </MemoryRouter>
  const { rerender } = render(field({ status: 'pending', options: [] }))
  for (const status of ['pending', 'error'] as const) {
    rerender(field({ status, options: [] }))
    expect(screen.getByRole('button')).toBeDisabled()
    expect(screen.queryByRole('link')).not.toBeInTheDocument()
  }
  rerender(field({ status: 'success', options: [{ value: 'id', label: 'Available' }] }))
  expect(screen.queryByRole('link')).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('button'))
  fireEvent.click(screen.getByRole('option', { name: 'Available' }))
  expect(change).toHaveBeenCalledWith('id')

  rerender(field({ status: 'success', options: [] }))
  expect(screen.getByRole('button')).toBeDisabled()
  const path = kind === 'agent' ? '/settings/agents' : '/settings/environments'
  const link = screen.getByRole('link')
  expect(link).toHaveAttribute('href', path)
  fireEvent.click(link)
  expect(screen.getByRole('status')).toHaveTextContent(path + ' from ' + from)
})
