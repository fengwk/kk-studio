// @vitest-environment node
import { ChildProcess, spawn } from 'node:child_process'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { stopLanPreview, withLanPreview } from './ide-lan-preview'

vi.mock('node:child_process', async importOriginal => ({
  ...await importOriginal<typeof import('node:child_process')>(),
  spawn: vi.fn(),
}))

beforeEach(() => {
  vi.useFakeTimers()
})
afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

function preview() {
  const child = new ChildProcess()
  const kill = vi.spyOn(child, 'kill').mockReturnValue(true)
  vi.mocked(spawn).mockReturnValue(child)
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response()))
  return { child, kill }
}

it('does not signal an exited preview', async () => {
  const { child, kill } = preview()
  Object.assign(child, { exitCode: 0 })
  await stopLanPreview(child)
  expect(kill).not.toHaveBeenCalled()
})

it('reports a preview still alive at the shutdown deadline', async () => {
  const { child, kill } = preview()
  const failed = vi.fn()
  const stopped = stopLanPreview(child).catch(failed)
  await vi.advanceTimersByTimeAsync(4999)
  expect(kill.mock.calls).toEqual([['SIGTERM']])
  expect(failed).not.toHaveBeenCalled()
  await vi.advanceTimersByTimeAsync(1)
  await stopped
  expect(failed.mock.calls[0]?.[0]).toMatchObject({ message: expect.stringContaining('did not exit') })
  expect(kill.mock.calls).toEqual([['SIGTERM'], ['SIGKILL']])
  expect(child.listenerCount('exit')).toBe(0)
})

it('waits for exit before propagating IDE initialization failure', async () => {
  const { child, kill } = preview()
  const error = new Error('permission denied')
  const run = vi.fn()
  const failed = vi.fn()
  const result = withLanPreview('127.0.0.1', '/', () => Promise.reject(error), run).catch(failed)
  await vi.advanceTimersByTimeAsync(0)
  expect(kill.mock.calls).toEqual([['SIGTERM']])
  expect(failed).not.toHaveBeenCalled()
  Object.assign(child, { signalCode: 'SIGTERM' })
  child.emit('exit', null, 'SIGTERM')
  await result
  expect(run).not.toHaveBeenCalled()
  expect(failed.mock.calls[0]?.[0]).toBe(error)
  expect(vi.getTimerCount()).toBe(0)
})

it('reports both initialization and shutdown failures', async () => {
  preview()
  const error = new Error('permission denied')
  const result = withLanPreview('127.0.0.1', '/', () => Promise.reject(error), vi.fn()).catch(reason => reason)
  await vi.advanceTimersByTimeAsync(5000)
  const failure = await result
  expect(failure).toBeInstanceOf(AggregateError)
  expect(failure.errors[0]).toBe(error)
  expect(failure.errors[1].message).toContain('did not exit')
})
