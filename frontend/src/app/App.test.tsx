import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { createMemoryRouter, RouterProvider } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import App from '@/app/App'
import { AppProviders } from '@/app/providers'
import { WorkspaceRoute } from '@/app/WorkspaceRoute'
import { AccountContext } from '@/features/account/account-context'
import { ApplicationEventProvider } from '@/shared/app-events'
import { setLocale } from '@/shared/i18n'
import { FakeWebSocketHarness } from '@/test-support/fake-websocket'

const first = '780cbbd3-a765-45df-aec6-8048b6d8ce2a'
const recent = 'ace3d346-d464-4fa5-b02c-ffb019ecf824'

function renderApp(path: string) {
  const router = createMemoryRouter([{ path: '*', element: <AppProviders><App /></AppProviders> }], { initialEntries: [path] })
  render(<RouterProvider router={router} />)
  return router
}

describe('workspace routes', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const spaces = [{ id: first, title: 'First', version: '0', defaultYoloEnabled: false },
        { id: recent, title: 'Recent', version: '0', defaultYoloEnabled: false }]
      const body = path === '/api/auth/me' ? { id: 'admin', username: 'admin', role: 'ADMIN', profile: {} }
        : path === '/api/chat-spaces' ? spaces : path.endsWith('/tree') ? { treeVersion: '0', folders: [] } : []
      return new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })
    }))
    vi.stubGlobal('ResizeObserver', class { observe() {} disconnect() {} })
  })
  afterEach(() => { setLocale('en-US'); vi.unstubAllGlobals(); localStorage.clear() })

  it('restores the last active workspace without creating a resource', async () => {
    localStorage.setItem('workspace-last-active:admin', recent)
    const router = renderApp('/')
    await waitFor(() => expect(router.state.location.pathname).toBe(`/chat-spaces/${recent}`), { timeout: 5000 })
    expect(await screen.findByRole('button', { name: 'Recent' }, { timeout: 5000 })).toBeInTheDocument()
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => !init?.method || init.method === 'GET')).toBe(true)
  })

  it('does not mount the old interactions route', async () => {
    renderApp('/interactions')
    expect(await screen.findByRole('alert')).toHaveTextContent('Resource unavailable')
    expect(fetch).not.toHaveBeenCalledWith('/api/chat-spaces', expect.anything())
  })

  // 测试意图：初次登录无空间时创建首个空间，分别在 en-US 与 zh-CN 下使用 Default / 默认 作为默认根目录名。
  it.each([
    { locale: 'en-US' as const, newSpaceLabel: 'New Chat Space', confirmLabel: 'Confirm', expectedRootFolder: 'Default' },
    { locale: 'zh-CN' as const, newSpaceLabel: '新建 Chat Space', confirmLabel: '确认', expectedRootFolder: '默认' },
  ])('uses $expectedRootFolder as rootFolderName when creating the initial space on first login in $locale', async ({
    locale,
    newSpaceLabel,
    confirmLabel,
    expectedRootFolder,
  }) => {
    setLocale(locale)
    const spaces: Array<Record<string, unknown>> = []
    const createBodies: Array<{ title: string; rootFolderName: string }> = []
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const method = (init?.method ?? 'GET').toUpperCase()
      if (input === '/api/auth/me') {
        return new Response(JSON.stringify({ id: 'admin', username: 'admin', role: 'ADMIN', profile: {} }), {
          headers: { 'Content-Type': 'application/json' },
        })
      }
      if (input === '/api/chat-spaces' && method === 'GET') {
        return new Response(JSON.stringify(spaces), { headers: { 'Content-Type': 'application/json' } })
      }
      if (input === '/api/chat-spaces' && method === 'POST') {
        const body = JSON.parse(String(init?.body)) as { title: string; rootFolderName: string }
        createBodies.push(body)
        const created = { id: first, title: body.title, version: '0', defaultYoloEnabled: false }
        spaces.push(created)
        return new Response(JSON.stringify(created), { status: 201, headers: { 'Content-Type': 'application/json' } })
      }
      if (input.endsWith('/tree')) {
        return new Response(JSON.stringify({ treeVersion: '0', folders: [{ id: 'f1', name: expectedRootFolder, children: [], resources: [] }] }), {
          headers: { 'Content-Type': 'application/json' },
        })
      }
      return new Response(JSON.stringify([]), { headers: { 'Content-Type': 'application/json' } })
    }))

    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const sockets = new FakeWebSocketHarness()
    const router = createMemoryRouter(
      [
        { path: '/', element: <WorkspaceRoute /> },
        { path: '/chat-spaces/:spaceId', element: <WorkspaceRoute /> },
      ],
      { initialEntries: ['/'] },
    )
    render(
      <QueryClientProvider client={queryClient}>
        <AccountContext.Provider
          value={{
            user: { id: 'admin', username: 'admin', role: 'ADMIN', profile: {} },
            refresh: async () => undefined,
            signOut: async () => undefined,
          }}
        >
          <ApplicationEventProvider socketFactory={sockets.factory}>
            <RouterProvider router={router} />
          </ApplicationEventProvider>
        </AccountContext.Provider>
      </QueryClientProvider>,
    )
    fireEvent.click(await screen.findByRole('button', { name: newSpaceLabel }))
    const dialog = await screen.findByRole('dialog', { name: newSpaceLabel })
    fireEvent.change(within(dialog).getByRole('textbox'), { target: { value: 'My Space' } })
    fireEvent.click(within(dialog).getByRole('button', { name: confirmLabel }))

    await waitFor(() => expect(router.state.location.pathname).toBe(`/chat-spaces/${first}`))
    expect(createBodies).toEqual([{ title: 'My Space', rootFolderName: expectedRootFolder }])
  })
})
