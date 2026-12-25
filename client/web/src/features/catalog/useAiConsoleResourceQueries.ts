import { useQuery } from '@tanstack/react-query'
import { ownAgentsQuery } from '@/shared/api/agent-queries'
import { agentService } from '@/shared/api/agent-service'
import { dropDataOnRejection } from '@/shared/api/query-rejection'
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

/** A rejected read drops only this list, not unrelated queries or an editor's draft. */
function useCatalogList<T>(queryKey: readonly string[], enabled: boolean, read: (signal: AbortSignal) => Promise<T[]>) {
  return useQuery({ queryKey, enabled, queryFn: dropDataOnRejection(read) })
}

export function useAiConsoleResourceQueries(
  enabled: AiConsoleResourceQueryEnabled,
): AiConsoleResourceQueries {
  const providersQuery = useCatalogList(queryKeys.providers.list, enabled.providers, agentService.listProviders)
  const modelsQuery = useCatalogList(queryKeys.models.list, enabled.models, agentService.listModels)
  const agentsQuery = useQuery({ ...ownAgentsQuery, enabled: enabled.agents })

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
