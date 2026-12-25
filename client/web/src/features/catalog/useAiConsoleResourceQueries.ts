import { useQuery } from '@tanstack/react-query'
import {
  modelsQuery, ownAgentsQuery, providersQuery, skillRepositoriesQuery, toolsQuery,
} from '@/shared/api/catalog-queries'
import { ownEnvironmentsQuery } from '@/features/environment/environment-queries'
import type {
  AgentDTO, EnvironmentDTO, ModelDTO, ProviderDTO, SkillRepositoryDTO, ToolCatalogEntryDTO,
} from '@/shared/api/generated/contracts'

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
    providers: ProviderDTO[]
    models: ModelDTO[]
    agents: AgentDTO[]
    toolCatalog: ToolCatalogEntryDTO[]
    environments: EnvironmentDTO[]
    skillRepositories: SkillRepositoryDTO[]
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

export function useAiConsoleResourceQueries(
  enabled: AiConsoleResourceQueryEnabled,
): AiConsoleResourceQueries {
  const providers = useQuery({ ...providersQuery, enabled: enabled.providers })
  const models = useQuery({ ...modelsQuery, enabled: enabled.models })
  const agents = useQuery({ ...ownAgentsQuery, enabled: enabled.agents })
  const tools = useQuery({ ...toolsQuery, enabled: enabled.tools })
  const environments = useQuery({ ...ownEnvironmentsQuery, enabled: Boolean(enabled.environments) })
  const skills = useQuery({ ...skillRepositoriesQuery, enabled: Boolean(enabled.skills) })

  return {
    queries: { providers, models, agents, tools, environments, skills },
    resources: {
      providers: providers.data ?? [],
      models: models.data ?? [],
      agents: agents.data ?? [],
      toolCatalog: tools.data ?? [],
      environments: environments.data ?? [],
      skillRepositories: skills.data ?? [],
    },
  }
}
