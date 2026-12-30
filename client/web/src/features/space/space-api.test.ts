import { expect, it, vi } from 'vitest'
import { createSpaceSession, listUsableEnvironments, listSpaceMembers, listSpaceUserDirectory } from './space-api'

it('uses typed Space membership, user-directory, and asset list endpoints', async () => {
  const fetchMock = vi.fn<typeof fetch>(async () => new Response('[]', { headers: { 'Content-Type': 'application/json' } }))
  vi.stubGlobal('fetch', fetchMock)
  try {
    await createSpaceSession('space-id', {
      title: 'Planning', environmentId: 'environment-id', workspaceMode: 'EXISTING', cwd: '/project', agentId: 'agent-id',
      contents: [{ type: 'TEXT', text: 'Start' }],
    }, 'request-key')
    await listSpaceMembers('space-id')
    await listUsableEnvironments()
    await listSpaceUserDirectory('space-id')
    expect(fetchMock.mock.calls.map(([path, init]) => [path, init?.method])).toEqual([
      ['/api/spaces/space-id/sessions', 'POST'],
      ['/api/spaces/space-id/members', 'GET'],
      ['/api/workbench/environments', 'GET'],
      ['/api/spaces/space-id/user-directory', 'GET'],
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
