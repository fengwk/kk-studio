import { request } from '@/shared/api/client'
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
} from '@/shared/api/generated/contracts'

export const agentService = {
  listProviders: (signal?: AbortSignal): Promise<ProviderDTO[]> =>
    request('GET /api/platform/providers', {}, { signal }),

  createProvider: (data: ProviderCreateDTO): Promise<ProviderDTO> =>
    request('POST /api/platform/providers', { body: data }),

  updateProvider: (name: string, data: ProviderUpdateDTO): Promise<ProviderDTO> =>
    request('PUT /api/platform/providers/{name}', { path: { name }, body: data }),

  deleteProvider: (name: string, expectedVersion: string): Promise<void> =>
    request('DELETE /api/platform/providers/{name}', {
      path: { name },
      query: { expectedVersion },
    }),

  listRemoteModels: (providerName: string): Promise<string[]> =>
    request('GET /api/platform/providers/{name}/remote-models', {
      path: { name: providerName },
    }),

  listModels: (signal?: AbortSignal): Promise<ModelDTO[]> =>
    request('GET /api/platform/models', {}, { signal }),

  createModel: (data: ModelCreateDTO): Promise<ModelDTO> =>
    request('POST /api/platform/models', { body: data }),

  updateModel: (modelName: string, data: ModelUpdateDTO): Promise<ModelDTO> =>
    request('PUT /api/platform/models/{*name}', { path: { name: modelName }, body: data }),

  deleteModel: (modelName: string, expectedVersion: string): Promise<void> =>
    request('DELETE /api/platform/models/{*name}', {
      path: { name: modelName },
      query: { expectedVersion },
    }),

  listModelCatalog: (
    query = '',
    cursor?: string | null,
    limit = 20,
  ): Promise<ModelCatalogPageDTO> =>
    request('GET /api/platform/model-catalog', {
      query: {
        ...(query.trim() ? { query: query.trim() } : {}),
        ...(cursor ? { cursor } : {}),
        limit,
      },
    }),

  refreshModelCatalog: (): Promise<ModelCatalogPageDTO> =>
    request('POST /api/platform/model-catalog/refresh', {}),

  getAgent: (id: string, signal?: AbortSignal): Promise<AgentDTO> =>
    request('GET /api/platform/agents/{id}', { path: { id } }, { signal }),

  listAgents: (signal?: AbortSignal): Promise<AgentDTO[]> =>
    request('GET /api/platform/agents', {}, { signal }),

  listTools: (signal?: AbortSignal): Promise<ToolCatalogEntryDTO[]> =>
    request('GET /api/platform/tools', {}, { signal }),

  createAgent: (data: AgentCreateDTO): Promise<AgentDTO> =>
    request('POST /api/platform/agents', { body: data }),

  updateAgent: (id: string, data: AgentUpdateDTO): Promise<AgentDTO> =>
    request('PUT /api/platform/agents/{id}', { path: { id }, body: data }),

  deleteAgent: (id: string, expectedVersion: string): Promise<void> =>
    request('DELETE /api/platform/agents/{id}', {
      path: { id },
      query: { expectedVersion },
    }),
}
