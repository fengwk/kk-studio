import { queryOptions } from '@tanstack/react-query'
import { queryKeys } from '@/shared/lib/query-keys'
import { agentService } from './agent-service'
import { mcpService } from './mcp-service'
import { dropDataOnRejection } from './query-rejection'
import { skillPackageService } from './skill-package-service'

// 当前用户的资源目录：同一份列表只在这里定义一次读取方式，各页面共用缓存。

export const providersQuery = queryOptions({
  queryKey: queryKeys.providers.list,
  queryFn: dropDataOnRejection(signal => agentService.listProviders(signal)),
})

export const modelsQuery = queryOptions({
  queryKey: queryKeys.models.list,
  queryFn: dropDataOnRejection(signal => agentService.listModels(signal)),
})

/** 当前用户自己的 Agent；空间内可用的 Agent 另有目录。 */
export const ownAgentsQuery = queryOptions({
  queryKey: queryKeys.agents.list,
  queryFn: dropDataOnRejection(signal => agentService.listAgents(signal)),
})

export const toolsQuery = queryOptions({
  queryKey: queryKeys.tools.list,
  queryFn: dropDataOnRejection(signal => agentService.listTools(signal)),
})

export const mcpServersQuery = queryOptions({
  queryKey: queryKeys.mcpServers.list,
  queryFn: dropDataOnRejection(signal => mcpService.list(signal)),
})

export const skillPackagesQuery = queryOptions({
  queryKey: queryKeys.skillPackages.list,
  queryFn: dropDataOnRejection(signal => skillPackageService.list(signal)),
})
