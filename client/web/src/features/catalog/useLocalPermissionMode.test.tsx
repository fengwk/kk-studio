import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'
import { environmentResourceQueryKeys } from '@/features/environment/local-resources'
import { useLocalPermissionMode } from './useLocalPermissionMode'
import { useLocalRuntimeProbe } from './useLocalRuntimeProbe'

const list = vi.hoisted(() => vi.fn())
vi.mock('@/features/environment/local-resources', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/features/environment/local-resources')>(),
  listLocalRuntimes: list,
}))

function Mode({ environment, runtime, online = true }: { environment: string | null; runtime: string; online?: boolean }) {
  return <span>{runtime}:{useLocalPermissionMode(environment, runtime, online) ?? 'none'}</span>
}

it('probes an online environment once for all of its cards', async () => {
  list.mockResolvedValue([
    { runtime: 'claude', permissionMode: 'bypass' },
    { runtime: 'pi', permissionMode: 'prompts_denied' },
  ])
  render(<QueryClientProvider client={new QueryClient()}>
    <Mode environment="a" runtime="claude" />
    <Mode environment="a" runtime="pi" />
    <Mode environment="b" runtime="codex" online={false} />
    <Mode environment={null} runtime="builtin" />
  </QueryClientProvider>)
  expect(await screen.findByText('claude:bypass')).toBeVisible()
  expect(screen.getByText('pi:prompts_denied')).toBeVisible()
  expect(screen.getByText('codex:none')).toBeVisible()
  expect(list).toHaveBeenCalledOnce()
})

it('shares one runtime query between the form probe and card permission lookup', async () => {
  list.mockClear()
  list.mockResolvedValue([{ runtime: 'claude', permissionMode: 'bypass' }])
  function Both() {
    const probe = useLocalRuntimeProbe('a', true)
    const mode = useLocalPermissionMode('a', 'claude', true)
    return <span>{probe.status}:{probe.runtimes.length}:{mode}</span>
  }
  render(<QueryClientProvider client={new QueryClient()}><Both /></QueryClientProvider>)
  expect(await screen.findByText('ready:1:bypass')).toBeVisible()
  expect(list).toHaveBeenCalledTimes(1)
})

it('shows loading during retry after a refetch failure and does not cancel an in-flight retry', async () => {
  list.mockReset()
  let resolveRetry!: (value: Array<{ runtime: string }>) => void
  let aborted = false
  list
    .mockResolvedValueOnce([{ runtime: 'claude', permissionMode: 'bypass' }])
    .mockRejectedValueOnce(new Error('probe failed'))
    .mockImplementationOnce((_env: string, signal?: AbortSignal) => new Promise((resolve) => {
      signal?.addEventListener('abort', () => { aborted = true })
      resolveRetry = resolve
    }))

  function ProbeView() {
    const probe = useLocalRuntimeProbe('env-retry', true)
    return (
      <div>
        <span data-testid="status">{probe.status}:{probe.runtimes.length}</span>
        <Mode environment="env-retry" runtime="claude" />
        <button type="button" onClick={probe.retry}>Retry</button>
      </div>
    )
  }

  const user = userEvent.setup()
  const queryClient = new QueryClient()
  render(<QueryClientProvider client={queryClient}><ProbeView /></QueryClientProvider>)

  expect(await screen.findByText('ready:1')).toBeInTheDocument()
  expect(screen.getByText('claude:bypass')).toBeVisible()
  await act(async () => {
    await queryClient.refetchQueries({ queryKey: environmentResourceQueryKeys.localRuntimes('env-retry') })
  })
  expect(await screen.findByText('error:0')).toBeInTheDocument()
  expect(list).toHaveBeenCalledTimes(2)
  expect(screen.getByText('claude:none')).toBeVisible()

  await user.click(screen.getByRole('button', { name: 'Retry' }))
  expect(screen.getByTestId('status')).toHaveTextContent('loading:0')

  await user.click(screen.getByRole('button', { name: 'Retry' }))
  expect(aborted).toBe(false)
  expect(list).toHaveBeenCalledTimes(3)

  await act(async () => {
    resolveRetry([{ runtime: 'codex' }])
  })
  expect(await screen.findByText('ready:1')).toBeInTheDocument()
})
