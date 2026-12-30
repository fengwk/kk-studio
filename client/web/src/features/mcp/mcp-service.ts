import { queryOptions } from '@tanstack/react-query'
import { request } from '@/shared/api/client'
import type { McpServerCreateDTO, McpServerDTO, McpServerUpdateDTO } from '@/shared/api/generated/contracts'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'

function serverPath(mcpServerId: string) {
  if (!isCanonicalPositiveSigned64(mcpServerId)) throw new Error('Invalid mcpServerId')
  return { mcpServerId }
}

export const mcpService = {
  list: (signal?: AbortSignal): Promise<McpServerDTO[]> =>
    request('GET /api/platform/mcp-servers', {}, { signal }),
  create: (body: McpServerCreateDTO): Promise<McpServerDTO> =>
    request('POST /api/platform/mcp-servers', { body }),
  update: (id: string, body: McpServerUpdateDTO): Promise<McpServerDTO> =>
    request('PUT /api/platform/mcp-servers/{mcpServerId}', { path: serverPath(id), body }),
  remove: (id: string, expectedVersion: string): Promise<void> =>
    request('DELETE /api/platform/mcp-servers/{mcpServerId}', { path: serverPath(id), query: { expectedVersion } }),
}

export const mcpServersQuery = queryOptions({
  queryKey: ['mcp-servers'],
  queryFn: ({ signal }) => mcpService.list(signal),
})
