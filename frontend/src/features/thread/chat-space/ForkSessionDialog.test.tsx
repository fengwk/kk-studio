import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { AccountContext } from '@/features/account/account-context'
import type { ChatSpaceDTO } from '@/shared/api/generated/contracts'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'
import { setLocale } from '@/shared/i18n'
import { ForkSessionDialog } from './ForkSessionDialog'

const userId = '00000000-0000-4000-8000-000000000001'
const sourceSpace: ChatSpaceDTO = { id: 'source', title: 'Source', version: '1', treeVersion: '1' }
const targetSpace: ChatSpaceDTO = { id: 'target', title: 'Target', version: '1', treeVersion: '1' }
const offlineEnvironment = testChatSpaceEnvironment({
  id: 'inherited', name: 'Inherited environment', ownerId: userId, status: 'OFFLINE', ready: false,
})
const readyEnvironment = testChatSpaceEnvironment({
  id: 'available', name: 'Available environment', ownerId: userId,
})

afterEach(() => {
  vi.unstubAllGlobals()
})

function renderDialog(cwd = '/work/source') {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } })
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost')
    if (url.pathname === '/api/chat-spaces') {
      return Response.json([sourceSpace, targetSpace])
    }
    if (url.pathname === '/api/chat-spaces/source/environments/available/directories') {
      return Response.json({ path: '/work/fork', parent: '/work', roots: ['/'], directories: [], hasMore: false })
    }
    const environmentMatch = url.pathname.match(/^\/api\/chat-spaces\/([^/]+)\/environments$/)
    if (environmentMatch) {
      return Response.json(environmentMatch[1] === sourceSpace.id ? [offlineEnvironment, readyEnvironment] : [readyEnvironment])
    }
    if (url.pathname === `/api/chat-spaces/${sourceSpace.id}/forks` && init?.method === 'POST') {
      return Response.json({ threadId: 'created-thread' })
    }
    throw new Error(`Unexpected request: ${init?.method ?? 'GET'} ${url.pathname}`)
  })
  vi.stubGlobal('fetch', fetchMock)
  const onCreated = vi.fn()
  render(
    <QueryClientProvider client={queryClient}>
      <AccountContext.Provider value={{
        user: { id: userId, username: 'tester', role: 'USER' }, refresh: async () => {}, signOut: async () => {},
      }}>
        <ForkSessionDialog
          space={sourceSpace}
          sourceSessionId="session"
          sourceThreadId="thread"
          turnEndEntryId="turn-end"
          title="Fork"
          placement={{ environmentId: offlineEnvironment.id, cwd }}
          hasUnsent={false}
          onCreated={onCreated}
          onClose={vi.fn()}
        />
      </AccountContext.Provider>
    </QueryClientProvider>,
  )
  return { onCreated }
}

describe('ForkSessionDialog', () => {
  it('shows the offline recovery state and required cwd hint, then enables creation with an online environment', async () => {
    const user = userEvent.setup()
    setLocale('en-US')
    renderDialog('')

    // The inherited placement cannot be submitted until both fields are valid.
    expect(await screen.findByRole('alert')).toHaveTextContent('The inherited Environment is offline.')
    expect(screen.getByRole('combobox', { name: 'Working directory' })).toBeDisabled()
    const createButton = screen.getByRole('button', { name: 'Create' })
    expect(createButton).toBeDisabled()

    const environmentSelect = screen.getByRole('button', { name: 'Environment' })
    expect(environmentSelect).toHaveTextContent('Choose an online environment')
    await waitFor(() => expect(environmentSelect).toBeEnabled())
    await user.click(environmentSelect)
    await user.click(screen.getByRole('option', { name: 'Available environment' }))
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()

    fireEvent.change(screen.getByRole('combobox', { name: 'Working directory' }), { target: { value: '/work/fork/' } })
    await waitFor(() => expect(createButton).toBeEnabled())
  })

  it('shows the required absolute directory hint when changing target space clears cwd', async () => {
    const user = userEvent.setup()
    setLocale('en-US')
    renderDialog()

    // The old absolute directory must not carry over to the other space.
    const targetSpaceSelect = screen.getByRole('button', { name: 'Target space' })
    await user.click(targetSpaceSelect)
    await user.click(screen.getByRole('option', { name: 'Target' }))

    expect(await screen.findByRole('combobox', { name: 'Working directory' })).toHaveValue('')
    expect(screen.getByRole('button', { name: 'Create' })).toBeDisabled()
  })
})
