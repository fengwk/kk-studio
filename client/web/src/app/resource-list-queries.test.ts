import { QueryClient, QueryObserver, type QueryKey, type QueryObserverOptions } from '@tanstack/react-query'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { chatSpaceAgentsQuery, chatSpaceEnvironmentsQuery, chatSpaceMembersQuery } from '@/features/chat-space/queries'
import { ownEnvironmentsQuery } from '@/features/environment/environment-queries'
import { mcpServersQuery, modelsQuery, ownAgentsQuery, providersQuery, skillPackagesQuery, toolsQuery } from '@/shared/api/catalog-queries'

const SPACE = '2701131776000000001'
let stop = () => {}
afterEach(() => {
  stop()
  vi.unstubAllGlobals()
})

interface ListQuery { queryKey: QueryKey, queryFn?: unknown }

function observe(query: ListQuery) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const observer = new QueryObserver(client, query as QueryObserverOptions)
  stop = observer.subscribe(() => {})
  return { observer, refetch: () => client.refetchQueries({ queryKey: query.queryKey }) }
}

describe('resource list queries', () => {
  it.each<[string, ListQuery]>([
    ['providers', providersQuery],
    ['models', modelsQuery],
    ['own agents', ownAgentsQuery],
    ['tools', toolsQuery],
    ['MCP servers', mcpServersQuery],
    ['skill packages', skillPackagesQuery],
    ['own environments', ownEnvironmentsQuery],
    ['space members', chatSpaceMembersQuery(SPACE)],
    ['space agents', chatSpaceAgentsQuery(SPACE)],
    ['space environments', chatSpaceEnvironmentsQuery(SPACE)],
  ])('hides the loaded %s once the server denies access', async (_, query) => {
    const respond = vi.fn().mockImplementation(async () => Response.json([]))
    vi.stubGlobal('fetch', respond)
    const { observer, refetch } = observe(query)
    await vi.waitFor(() => expect(observer.getCurrentResult()).toMatchObject({ status: 'success', data: [] }))

    respond.mockImplementation(async () => Response.json({ message: 'denied' }, { status: 403 }))
    await refetch()

    expect(observer.getCurrentResult()).toMatchObject({ status: 'error', data: undefined })
  })
})
