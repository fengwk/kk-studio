import type { PropsWithChildren } from 'react'
import { act, renderHook, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { listEnvironmentSkills } from '@/features/environment/local-resources'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'
import { testEnvironment } from '@/test-support/environment-test-fixtures'
import { useAgentSkillCandidates } from './useAgentSkillCandidates'

vi.mock('@/features/environment/local-resources', () => ({
  listEnvironmentSkills: vi.fn(),
}))

const first = testEnvironment({ id: 'env-a', name: 'A', ready: true })
const second = testEnvironment({ id: 'env-b', name: 'B', ready: true })
const offline = testEnvironment({ id: 'env-c', name: 'C', ready: false, status: 'OFFLINE' })

function setup(environments: EnvironmentDTO[], localEnvironmentId?: string | null) {
  return renderHook(
    ({ scope }: { scope?: string | null }) => useAgentSkillCandidates(environments, scope),
    { initialProps: { scope: localEnvironmentId }, wrapper: ({ children }: PropsWithChildren) => <>{children}</> },
  )
}

beforeEach(() => {
  vi.mocked(listEnvironmentSkills).mockReset()
})

describe('useAgentSkillCandidates', () => {
  it('queries online environments for Builtin Agents, deduplicates, filters invalid, and sorts by code point', async () => {
    vi.mocked(listEnvironmentSkills).mockImplementation(async (environmentId) => environmentId === first.id
      ? [
          { name: '制图', description: 'Graphics', status: 'installed' },
          { name: 'review', description: 'z', status: 'installed' },
          { name: 'missing-skill', status: 'missing' },
          { name: 'invalid-skill', status: 'invalid' },
          { name: 'removed-skill', status: 'removed' },
        ]
      : [
          { name: 'Git Helper', description: 'Repository', status: 'installed' },
          { name: 'review', description: 'a', status: 'local' },
        ])
    const { result } = setup([first, offline, second], undefined)
    act(() => result.current.refresh())
    await waitFor(() => expect(result.current.snapshot.loading).toBe(false))
    expect(vi.mocked(listEnvironmentSkills).mock.calls.map(call => call[0]).sort()).toEqual(['env-a', 'env-b'])
    expect(result.current.snapshot).toEqual({
      items: [
        { name: 'Git Helper', description: 'Repository' },
        { name: 'review', description: 'a' },
        { name: '制图', description: 'Graphics' },
      ],
      loading: false,
      attempted: true,
      failed: 0,
      total: 2,
    })
  })

  it('queries only the pinned Environment for a Local Agent', async () => {
    vi.mocked(listEnvironmentSkills).mockResolvedValue([{ name: 'review', status: 'installed' }])
    const { result } = setup([first, second], second.id)
    act(() => result.current.refresh())
    await waitFor(() => expect(result.current.snapshot.loading).toBe(false))
    expect(listEnvironmentSkills).toHaveBeenCalledTimes(1)
    expect(listEnvironmentSkills).toHaveBeenCalledWith('env-b', expect.any(AbortSignal))
    expect(result.current.snapshot.items).toEqual([{ name: 'review', description: null }])
  })

  it('does not query other Environments when the Local binding is offline or unset', async () => {
    const { result } = setup([first, offline], offline.id)
    act(() => result.current.refresh())
    expect(listEnvironmentSkills).not.toHaveBeenCalled()
    expect(result.current.snapshot).toEqual({
      items: [], loading: false, attempted: true, failed: 0, total: 0,
    })

    const empty = setup([first], '')
    act(() => empty.result.current.refresh())
    expect(listEnvironmentSkills).not.toHaveBeenCalled()
    expect(empty.result.current.snapshot.attempted).toBe(true)
  })

  it('keeps successful candidates visible after partial failure and retries', async () => {
    vi.mocked(listEnvironmentSkills).mockImplementation(async (environmentId) => {
      if (environmentId === first.id) throw new Error('offline')
      return [{ name: 'review', status: 'installed' }]
    })
    const { result } = setup([first, second], undefined)
    act(() => result.current.refresh())
    await waitFor(() => expect(result.current.snapshot.loading).toBe(false))
    expect(result.current.snapshot.failed).toBe(1)
    expect(result.current.snapshot.total).toBe(2)
    expect(result.current.snapshot.items).toEqual([{ name: 'review', description: null }])

    vi.mocked(listEnvironmentSkills).mockResolvedValue([{ name: 'review', status: 'installed' }])
    act(() => result.current.refresh())
    await waitFor(() => expect(result.current.snapshot.loading).toBe(false))
    expect(result.current.snapshot.failed).toBe(0)
  })

  it('clears cached candidates when the Local Environment binding changes', async () => {
    vi.mocked(listEnvironmentSkills).mockImplementation(async (environmentId) => (
      [{ name: environmentId === first.id ? 'from-a' : 'from-b', status: 'installed' }]
    ))
    const { result, rerender } = setup([first, second], first.id)
    act(() => result.current.refresh())
    await waitFor(() => expect(result.current.snapshot.items).toEqual([{ name: 'from-a', description: null }]))
    rerender({ scope: second.id })
    expect(result.current.snapshot).toEqual({
      items: [], loading: false, attempted: false, failed: 0, total: 0,
    })
    act(() => result.current.refresh())
    await waitFor(() => expect(result.current.snapshot.items).toEqual([{ name: 'from-b', description: null }]))
    expect(listEnvironmentSkills).toHaveBeenCalledTimes(2)
    expect(listEnvironmentSkills).toHaveBeenLastCalledWith('env-b', expect.any(AbortSignal))
  })

  it('aborts in-flight skill reads when the scope changes', async () => {
    let rejectFirst!: (reason: unknown) => void
    vi.mocked(listEnvironmentSkills).mockImplementation((_environmentId, signal) => new Promise((_resolve, reject) => {
      rejectFirst = reject
      signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')), { once: true })
    }))
    const { result, rerender } = setup([first, second], first.id)
    act(() => result.current.refresh())
    const firstSignal = vi.mocked(listEnvironmentSkills).mock.calls[0]?.[1]
    expect(firstSignal?.aborted).toBe(false)

    rerender({ scope: second.id })
    expect(firstSignal?.aborted).toBe(true)
    expect(rejectFirst).toBeTypeOf('function')
  })
})
