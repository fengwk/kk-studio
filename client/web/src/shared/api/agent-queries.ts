import { queryOptions } from '@tanstack/react-query'
import { queryKeys } from '@/shared/lib/query-keys'
import { agentService } from './agent-service'
import { dropDataOnRejection } from './query-rejection'

/** 当前用户自己的 Agent 目录。 */
export const ownAgentsQuery = queryOptions({
  queryKey: queryKeys.agents.list,
  queryFn: dropDataOnRejection(signal => agentService.listAgents(signal)),
})
