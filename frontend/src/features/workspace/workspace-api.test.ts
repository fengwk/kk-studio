import { expect, it, vi } from 'vitest'
import { listChatSpaceMembers, listChatSpaceUserDirectory, shareChatSpaceEnvironment, unshareChatSpaceAgent } from './workspace-api'

it('uses typed ChatSpace membership, user-directory, and asset-share endpoints', async () => {
  const fetchMock = vi.fn<typeof fetch>(async () => new Response('[]', { headers: { 'Content-Type': 'application/json' } }))
  vi.stubGlobal('fetch', fetchMock)
  try {
    await listChatSpaceMembers('space-id')
    await listChatSpaceUserDirectory('space-id')
    await shareChatSpaceEnvironment('space-id', 'environment-id')
    await unshareChatSpaceAgent('space-id', 'agent-id')
    expect(fetchMock.mock.calls.map(([path, init]) => [path, init?.method])).toEqual([
      ['/api/chat-spaces/space-id/members', 'GET'],
      ['/api/chat-spaces/space-id/user-directory', 'GET'],
      ['/api/chat-spaces/space-id/environments/environment-id', 'PUT'],
      ['/api/chat-spaces/space-id/agents/agent-id', 'DELETE'],
    ])
  } finally {
    vi.unstubAllGlobals()
  }
})
