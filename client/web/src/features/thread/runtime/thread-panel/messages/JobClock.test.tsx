import { act, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { JobClock } from './JobClock'
import { useJobClock } from './job-clock-context'
function Clock() { return <span>{useJobClock()}</span> }
afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks() })
it('shares one timer, pauses hidden pages, and releases it when no jobs remain', () => {
  vi.useFakeTimers(); vi.setSystemTime(1000)
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false)
  const { rerender, unmount } = render(<JobClock active><Clock /><Clock /></JobClock>)
  expect(vi.getTimerCount()).toBe(1)
  act(() => vi.advanceTimersByTime(1000))
  expect(screen.getAllByText('2000')).toHaveLength(2)
  hidden.mockReturnValue(true)
  act(() => document.dispatchEvent(new Event('visibilitychange')))
  expect(vi.getTimerCount()).toBe(0)
  act(() => vi.advanceTimersByTime(1000))
  expect(screen.getAllByText('2000')).toHaveLength(2)
  hidden.mockReturnValue(false)
  act(() => document.dispatchEvent(new Event('visibilitychange')))
  expect(screen.getAllByText('3000')).toHaveLength(2)
  rerender(<JobClock active={false}><Clock /></JobClock>)
  expect(vi.getTimerCount()).toBe(0)
  unmount()
})
it('does not schedule a clock for history alone', () => {
  vi.useFakeTimers()
  const { unmount } = render(<JobClock active={false}><Clock /></JobClock>)
  expect(vi.getTimerCount()).toBe(0)
  unmount()
})
