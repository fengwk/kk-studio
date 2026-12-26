import { queryOptions } from '@tanstack/react-query'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'
import { environmentService } from '@/features/environment/environment-service'
import { dropDataOnRejection } from '@/shared/api/query-rejection'
import { queryKeys } from '@/shared/lib/query-keys'
import { environmentResourceQueryKeys, listLocalRuntimes } from './local-resources'

/** 当前用户自己的环境卡片。 */
export const ownEnvironmentsQuery = queryOptions({
  queryKey: queryKeys.environments.list,
  queryFn: dropDataOnRejection(signal => environmentService.listEnvironments(signal)),
})

/**
 * 运行进度只存在于 owner 内存，服务端不持久化也不为每条进度广播事件；
 * 因此对当前有租约的卡片按固定周期回读快照，连接状态本身仍由 changed 事件驱动。
 */
const ENVIRONMENT_RUNTIME_REFRESH_INTERVAL_MS = 5_000

/**
 * CONNECTING 期间已有有效 owner 与配置错误，runtime 端点允许读取；
 * 只有 OFFLINE（没有有效 owner 租约）才不发出请求。
 */
export function environmentRuntimeQueryOptions(environment: EnvironmentDTO) {
  return {
    queryKey: queryKeys.environments.runtime(environment.id),
    queryFn: () => environmentService.getEnvironmentRuntime(environment.id),
    enabled: environment.status !== 'OFFLINE',
    refetchInterval: ENVIRONMENT_RUNTIME_REFRESH_INTERVAL_MS,
  }
}

/** 本机运行时探测：同一 Environment 的环境页、卡片与 Agent 表单共用同一缓存项。 */
export function localRuntimesQueryOptions(environmentId: string) {
  return queryOptions({
    queryKey: environmentResourceQueryKeys.localRuntimes(environmentId),
    queryFn: ({ signal }) => listLocalRuntimes(environmentId, signal),
    staleTime: 5 * 60 * 1000,
    retry: false,
  })
}
