import { useQuery } from '@tanstack/react-query'
import { ApiError } from '@/shared/api/client'
import { agentService } from '@/shared/api/agent-service'
import { skillLibraryService } from '@/shared/api/skill-library-service'
import { environmentService } from '@/features/environment/environment-service'
import { queryKeys } from '@/shared/lib/query-keys'
import type { ModelDTO } from '@/shared/api/generated/contracts'

export interface AiConsoleResourceQueries {
  queries: {
    providers: ReturnType<typeof useQuery>
    models: ReturnType<typeof useQuery>
    agents: ReturnType<typeof useQuery>
    tools: ReturnType<typeof useQuery>
    environments: ReturnType<typeof useQuery>
    skills: ReturnType<typeof useQuery>
  }
  resources: {
    providers: Awaited<ReturnType<typeof agentService.listProviders>>
    models: ModelDTO[]
    agents: Awaited<ReturnType<typeof agentService.listAgents>>
    toolCatalog: Awaited<ReturnType<typeof agentService.listTools>>
    environments: Awaited<ReturnType<typeof environmentService.listEnvironments>>
    skillRepositories: Awaited<ReturnType<typeof skillLibraryService.list>>
  }
}

export interface AiConsoleResourceQueryEnabled {
  providers: boolean
  models: boolean
  agents: boolean
  tools: boolean
  environments?: boolean
  skills?: boolean
}

/** A definitive failure invalidates this list, not unrelated queries or an editor's draft. */
function useCatalogList<T>(queryKey: readonly string[], enabled: boolean, read: (signal: AbortSignal) => Promise<T[]>) {
  return useQuery({ queryKey, enabled, queryFn: async ({ client, signal }) => {
    try {
      return await read(signal)
    } catch (failure) {
      const temporary = failure instanceof ApiError && (failure.status == null
        ? failure.code === 'network_error' || failure.code === 'timeout'
        : failure.status === 408 || failure.status === 429 || (failure.status >= 500 && failure.status < 600))
      if (!signal.aborted && !temporary) {
        // Keep the observer and let React Query report the error. Resetting/removing the query
        // would also reset its error or retry it; [] would incorrectly declare a known empty list.
        const entry = client.getQueryCache().find({ queryKey, exact: true })
        if (entry && entry.state.data !== undefined) {
          entry.setState({ data: undefined, dataUpdatedAt: 0, status: 'pending', error: null })
        }
      }
      throw failure
    }
  } })
}

export function useAiConsoleResourceQueries(
  enabled: AiConsoleResourceQueryEnabled,
): AiConsoleResourceQueries {
  const providersQuery = useCatalogList(queryKeys.providers.list, enabled.providers, agentService.listProviders)
  const modelsQuery = useCatalogList(queryKeys.models.list, enabled.models, agentService.listModels)
  const agentsQuery = useCatalogList(queryKeys.agents.list, enabled.agents, agentService.listAgents)

  const toolsQuery = useQuery({
    queryKey: queryKeys.tools.list,
    queryFn: () => agentService.listTools(),
    enabled: enabled.tools,
  })

  const environmentsQuery = useQuery({
    queryKey: queryKeys.environments.list,
    queryFn: () => environmentService.listEnvironments(),
    enabled: Boolean(enabled.environments),
  })

  const skillsQuery = useCatalogList(queryKeys.skillRepositories.list, Boolean(enabled.skills), skillLibraryService.list)

  return {
    queries: {
      providers: providersQuery,
      models: modelsQuery,
      agents: agentsQuery,
      tools: toolsQuery,
      environments: environmentsQuery,
      skills: skillsQuery,
    },
    resources: {
      providers: providersQuery.data ?? [],
      models: modelsQuery.data ?? [],
      agents: agentsQuery.data ?? [],
      toolCatalog: toolsQuery.data ?? [],
      environments: environmentsQuery.data ?? [],
      skillRepositories: skillsQuery.data ?? [],
    },
  }
}
