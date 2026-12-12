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

  listAgents: (signal?: AbortSignal): Promise<AgentDTO[]> =>
    request('GET /api/platform/agents', {}, { signal }),

  listTools: (): Promise<ToolCatalogEntryDTO[]> =>
    request('GET /api/platform/tools', {}),

  createAgent: (data: AgentCreateDTO): Promise<AgentDTO> =>
    request('POST /api/platform/agents', { body: data }),

  updateAgent: (name: string, data: AgentUpdateDTO): Promise<AgentDTO> =>
    request('PUT /api/platform/agents/{name}', { path: { name }, body: data }),

  archiveAgent: (name: string, expectedVersion: string): Promise<void> =>
    request('POST /api/platform/agents/{name}/archive', {
      path: { name },
      query: { expectedVersion },
    }),

  deleteAgent: (name: string, expectedVersion: string): Promise<void> =>
    request('DELETE /api/platform/agents/{name}', {
      path: { name },
      query: { expectedVersion },
    }),

  restoreAgent: (agentId: string, version: string): Promise<AgentDTO> =>
    request('POST /api/platform/agents/{agentId}/restore', {
      path: { agentId },
      body: { version },
    }),
}
