import { render, screen } from '@testing-library/react'
import { useContext } from 'react'
import { expect, it, vi } from 'vitest'
import type { TextDialogueMessage } from '../../thread-timeline/thread-timeline-types'
import { JobViewsContext } from './JobViewsContext'
import { JobViewsProvider } from './JobViewsProvider'

it('does not broadcast unchanged job views on text deltas and still publishes control changes', () => {
  const observed = vi.fn()
  function Consumer() {
    const { controlId } = useContext(JobViewsContext)
    observed()
    return <span>{controlId}</span>
  }
  const child = <Consumer />
  const jobs = [] as const
  const text: TextDialogueMessage = {
    id: 'assistant', role: 'assistant', subjectEntryId: null, createdAt: 1, status: 'streaming', text: 'first',
  }
  const { rerender } = render(<JobViewsProvider messages={[text]} runtime={{ jobs, controlId: '100' }}>{child}</JobViewsProvider>)
  observed.mockClear()

  const messages = [{ ...text, text: 'first delta' }]
  rerender(<JobViewsProvider messages={messages} runtime={{ jobs, controlId: '100' }}>{child}</JobViewsProvider>)
  expect(observed).not.toHaveBeenCalled()

  rerender(<JobViewsProvider messages={messages} runtime={{ jobs, controlId: '101' }}>{child}</JobViewsProvider>)
  expect(screen.getByText('101')).toBeInTheDocument()
})
