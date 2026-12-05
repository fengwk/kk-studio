import { useQuery } from '@tanstack/react-query'
import { agentService } from '@/shared/api/agent-service'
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
  }
  resources: {
    providers: Awaited<ReturnType<typeof agentService.listProviders>>
    models: ModelDTO[]
    agents: Awaited<ReturnType<typeof agentService.listAgents>>
    toolCatalog: Awaited<ReturnType<typeof agentService.listTools>>
    environments: Awaited<ReturnType<typeof environmentService.listEnvironments>>
  }
}

export interface AiConsoleResourceQueryEnabled {
  providers: boolean
  models: boolean
  agents: boolean
  tools: boolean
  environments?: boolean
}

export function useAiConsoleResourceQueries(
  enabled: AiConsoleResourceQueryEnabled,
): AiConsoleResourceQueries {
  const providersQuery = useQuery({
    queryKey: queryKeys.providers.list,
    queryFn: () => agentService.listProviders(),
    enabled: enabled.providers,
  })

  const modelsQuery = useQuery({
    queryKey: queryKeys.models.list,
    queryFn: () => agentService.listModels(),
    enabled: enabled.models,
  })

  const agentsQuery = useQuery({
    queryKey: queryKeys.agents.list,
    queryFn: () => agentService.listAgents(),
    enabled: enabled.agents,
  })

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

  return {
    queries: {
      providers: providersQuery,
      models: modelsQuery,
      agents: agentsQuery,
      tools: toolsQuery,
      environments: environmentsQuery,
    },
    resources: {
      providers: providersQuery.data ?? [],
      models: modelsQuery.data ?? [],
      agents: agentsQuery.data ?? [],
      toolCatalog: toolsQuery.data ?? [],
      environments: environmentsQuery.data ?? [],
    },
  }
}
