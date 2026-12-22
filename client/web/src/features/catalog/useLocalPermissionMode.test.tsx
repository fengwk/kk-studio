import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import { useLocalPermissionMode } from './useLocalPermissionMode'

const list = vi.hoisted(() => vi.fn())
vi.mock('@/features/environment/local-resources', () => ({ listLocalRuntimes: list }))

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
