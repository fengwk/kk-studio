import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { AccountContext } from '@/features/account/account-context'
import type { ChatSpaceDTO, ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { testChatSpaceEnvironment } from '@/test-support/environment-test-fixtures'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { setLocale } from '@/shared/i18n'
import { ForkSessionDialog } from './ForkSessionDialog'

const userId = '00000000-0000-4000-8000-000000000001'
const sourceSpace: ChatSpaceDTO = { id: 'source', title: 'Source', version: '1', treeVersion: '1' }
const parentGroupId = '00000000-0000-4000-8000-000000000010'
const nestedGroupId = '00000000-0000-4000-8000-000000000011'
const spaceTree: ChatSpaceTreeDTO = {
  treeVersion: '1',
  groups: [
    { id: parentGroupId, parentId: null, name: 'Work', position: 0 },
    { id: nestedGroupId, parentId: parentGroupId, name: 'Specs', position: 0 },
  ],
  sessions: [
    {
      workspaceMode: 'EXISTING',
      id: 'session',
      groupId: nestedGroupId,
      position: 0,
      title: 'Origin',
      branches: [],
      environmentId: 'available',
      cwd: '/work/source',
      createdByUserId: userId,
    },
  ],
}
/** The event stream is one version ahead of the HTTP tree: another member just created a folder. */
const streamedTree: ChatSpaceTreeDTO = {
  ...spaceTree,
  treeVersion: '2',
  groups: [...spaceTree.groups, { id: '00000000-0000-4000-8000-000000000012', parentId: null, name: 'Fresh', position: 1 }],
}
const offlineEnvironment = testChatSpaceEnvironment({
  id: 'inherited', name: 'Inherited environment', ownerId: userId, status: 'OFFLINE',
})
const readyEnvironment = testChatSpaceEnvironment({
  id: 'available', name: 'Available environment', ownerId: userId,
})

afterEach(() => {
  vi.unstubAllGlobals()
})

function renderDialog(cwd = '/work/source', environmentId = offlineEnvironment.id) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  queryClient.setQueryData(chatSpaceKeys.tree(sourceSpace.id), streamedTree)
  const submittedBodies: unknown[] = []
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost')
    if (url.pathname === `/api/chat-spaces/${sourceSpace.id}/tree`) {
      return Response.json(spaceTree)
    }
    if (url.pathname === '/api/chat-spaces/source/environments/available/directories') {
      return Response.json({ path: '/work/fork', parent: '/work', roots: ['/'], directories: [], hasMore: false })
    }
    if (url.pathname === `/api/chat-spaces/${sourceSpace.id}/environments`) {
      return Response.json([offlineEnvironment, readyEnvironment])
    }
    if (url.pathname.endsWith('/workspace-capability')) return Response.json({ available: true })
    if (url.pathname === `/api/chat-spaces/${sourceSpace.id}/forks` && init?.method === 'POST') {
      submittedBodies.push(JSON.parse(String(init.body)))
      return Response.json({ sessionId: 'created-session', threadId: 'created-thread', treeVersion: '2' })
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
          placement={{ environmentId, cwd }}
          hasUnsent={false}
          onCreated={onCreated}
          onClose={vi.fn()}
        />
      </AccountContext.Provider>
    </QueryClientProvider>,
  )
  return { onCreated, queryClient, submittedBodies }
}

describe('ForkSessionDialog', () => {
  it('shows the offline recovery state and required cwd hint, then enables creation with an online environment', async () => {
    const user = userEvent.setup()
    setLocale('en-US')
    renderDialog('')

    // The inherited placement cannot be submitted until both fields are valid.
    expect(await screen.findByRole('alert')).toHaveTextContent('The inherited Environment is offline.')
    await user.click(screen.getByRole('button', { name: 'Directory type' }))
    await user.click(await screen.findByRole('option', { name: 'Use existing directory' }))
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

  it('keeps the space tree delivered by the event stream', async () => {
    const user = userEvent.setup()
    setLocale('en-US')
    const { queryClient } = renderDialog('/work/source', readyEnvironment.id)

    await waitFor(() => expect(screen.getByRole('button', { name: 'Create' })).toBeEnabled())
    await user.click(screen.getByRole('button', { name: 'Folder' }))
    expect(screen.getByRole('option', { name: 'Fresh' })).toBeInTheDocument()
    expect(queryClient.getQueryData(chatSpaceKeys.tree(sourceSpace.id))).toEqual(streamedTree)
  })

  it('defaults to the source session folder in the current space and allows switching folders', async () => {
    const user = userEvent.setup()
    setLocale('en-US')
    const { onCreated, submittedBodies } = renderDialog('/work/source', readyEnvironment.id)

    expect(screen.queryByRole('button', { name: 'Target space' })).toBeNull()
    const folderSelect = screen.getByRole('button', { name: 'Folder' })
    await waitFor(() => expect(folderSelect).toHaveTextContent('Work / Specs'))

    await user.click(screen.getByRole('button', { name: 'Directory type' }))
    await user.click(await screen.findByRole('option', { name: 'Use existing directory' }))
    await user.click(screen.getByRole('button', { name: 'Create' }))
    await waitFor(() => expect(onCreated).toHaveBeenCalledWith('created-thread'))
    expect(submittedBodies).toEqual([
      {
        sourceSessionId: 'session',
        sourceThreadId: 'thread',
        turnEndEntryId: 'turn-end',
        title: 'Fork',
        environmentId: readyEnvironment.id,
        workspaceMode: 'EXISTING',
        cwd: '/work/source',
        groupId: nestedGroupId,
      },
    ])
  })
})
