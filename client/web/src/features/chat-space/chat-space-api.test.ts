import { expect, it, vi } from 'vitest'
import { createChatSpaceSession, listChatSpaceEnvironments, listChatSpaceMembers, listChatSpaceUserDirectory, shareChatSpaceEnvironment, unshareChatSpaceAgent } from './chat-space-api'

it('uses typed ChatSpace membership, user-directory, and asset-share endpoints', async () => {
  const fetchMock = vi.fn<typeof fetch>(async () => new Response('[]', { headers: { 'Content-Type': 'application/json' } }))
  vi.stubGlobal('fetch', fetchMock)
  try {
    await createChatSpaceSession('space-id', {
      title: 'Planning', environmentId: 'environment-id', workspaceMode: 'EXISTING', cwd: '/project', agentId: 'agent-id',
      contents: [{ type: 'TEXT', text: 'Start' }],
    }, 'request-key')
    await listChatSpaceMembers('space-id')
    await listChatSpaceEnvironments('space-id')
    await listChatSpaceUserDirectory('space-id')
    await shareChatSpaceEnvironment('space-id', 'environment-id')
    await unshareChatSpaceAgent('space-id', 'agent-id')
    expect(fetchMock.mock.calls.map(([path, init]) => [path, init?.method])).toEqual([
      ['/api/chat-spaces/space-id/sessions', 'POST'],
      ['/api/chat-spaces/space-id/members', 'GET'],
      ['/api/chat-spaces/space-id/environments', 'GET'],
      ['/api/chat-spaces/space-id/user-directory', 'GET'],
      ['/api/chat-spaces/space-id/environments/environment-id', 'PUT'],
      ['/api/chat-spaces/space-id/agents/agent-id', 'DELETE'],
    ])
    expect(JSON.parse(String(fetchMock.mock.calls[0]?.[1]?.body))).toEqual({
      title: 'Planning', environmentId: 'environment-id', workspaceMode: 'EXISTING', cwd: '/project', agentId: 'agent-id',
      contents: [{ type: 'TEXT', text: 'Start' }],
    })
    expect(new Headers(fetchMock.mock.calls[0]?.[1]?.headers).get('Idempotency-Key')).toBe('request-key')
  } finally {
    vi.unstubAllGlobals()
  }
})
