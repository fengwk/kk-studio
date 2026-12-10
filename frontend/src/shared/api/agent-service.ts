import {
  request,
  type RequestOptions,
  type RouteArgs,
  type RouteResponse,
} from '@/shared/api/client'
import { parseJsonPreservingPathEqualsNumbers } from '@/shared/lib/lossless-json-number'
import type {
  AgentCreateDTO,
  AgentDTO,
  AgentUpdateDTO,
  ModelCatalogPageDTO,
  ModelCreateDTO,
  ModelDTO,
  ModelUpdateDTO,
  ProviderCreateDTO,
  ProviderDTO,
  ProviderUpdateDTO,
  ToolCatalogEntryDTO,
  ApiRoutes,
} from '@/shared/api/generated/contracts'

type CatalogRequester = <R extends keyof ApiRoutes>(
  route: R,
  args: RouteArgs<R>,
  options?: RequestOptions,
) => Promise<RouteResponse<R>>

function createAgentService(catalogRequest: CatalogRequester = request) {
  return {
    listProviders: (signal?: AbortSignal): Promise<ProviderDTO[]> =>
      catalogRequest('GET /api/platform/providers', {}, { signal }),

    createProvider: (data: ProviderCreateDTO): Promise<ProviderDTO> =>
      catalogRequest('POST /api/platform/providers', { body: data }),

    updateProvider: (name: string, data: ProviderUpdateDTO): Promise<ProviderDTO> =>
      catalogRequest('PUT /api/platform/providers/{name}', { path: { name }, body: data }),

    deleteProvider: (name: string, expectedVersion: string): Promise<void> =>
      catalogRequest('DELETE /api/platform/providers/{name}', {
        path: { name },
        query: { expectedVersion },
      }),

    listRemoteModels: (providerName: string): Promise<string[]> =>
      catalogRequest('GET /api/platform/providers/{name}/remote-models', {
        path: { name: providerName },
      }),

    listModels: (signal?: AbortSignal): Promise<ModelDTO[]> =>
      catalogRequest('GET /api/platform/models', {}, {
        signal, jsonParser: parseJsonPreservingPathEqualsNumbers,
      }),

    createModel: (data: ModelCreateDTO): Promise<ModelDTO> =>
      catalogRequest('POST /api/platform/models', { body: data }, {
        jsonParser: parseJsonPreservingPathEqualsNumbers,
      }),

    updateModel: (modelName: string, data: ModelUpdateDTO): Promise<ModelDTO> =>
      catalogRequest('PUT /api/platform/models/{*name}', { path: { name: modelName }, body: data }, {
        jsonParser: parseJsonPreservingPathEqualsNumbers,
      }),

    deleteModel: (modelName: string, expectedVersion: string): Promise<void> =>
      catalogRequest('DELETE /api/platform/models/{*name}', {
        path: { name: modelName },
        query: { expectedVersion },
      }),

    listModelCatalog: (
      query = '',
      cursor?: string | null,
      limit = 20,
    ): Promise<ModelCatalogPageDTO> =>
      catalogRequest(
        'GET /api/platform/model-catalog',
        {
          query: {
            ...(query.trim() ? { query: query.trim() } : {}),
            ...(cursor ? { cursor } : {}),
            limit,
          },
        },
        { jsonParser: parseJsonPreservingPathEqualsNumbers },
      ),

    refreshModelCatalog: (): Promise<ModelCatalogPageDTO> =>
      catalogRequest('POST /api/platform/model-catalog/refresh', {}, {
        jsonParser: parseJsonPreservingPathEqualsNumbers,
      }),

    listAgents: (signal?: AbortSignal): Promise<AgentDTO[]> =>
      catalogRequest('GET /api/platform/agents', {}, { signal }),

    listTools: (): Promise<ToolCatalogEntryDTO[]> =>
      catalogRequest('GET /api/platform/tools', {}),

    createAgent: (data: AgentCreateDTO): Promise<AgentDTO> =>
      catalogRequest('POST /api/platform/agents', { body: data }),

    updateAgent: (name: string, data: AgentUpdateDTO): Promise<AgentDTO> =>
      catalogRequest('PUT /api/platform/agents/{name}', { path: { name }, body: data }),

    archiveAgent: (name: string, expectedVersion: string): Promise<void> =>
      catalogRequest('POST /api/platform/agents/{name}/archive', {
        path: { name },
        query: { expectedVersion },
      }),

    deleteAgent: (name: string, expectedVersion: string): Promise<void> =>
      catalogRequest('DELETE /api/platform/agents/{name}', {
        path: { name },
        query: { expectedVersion },
      }),

    restoreAgent: (agentId: string, version: string): Promise<AgentDTO> =>
      catalogRequest('POST /api/platform/agents/{agentId}/restore', {
        path: { agentId },
        body: { version },
      }),

  }
}

export const agentService = createAgentService()
