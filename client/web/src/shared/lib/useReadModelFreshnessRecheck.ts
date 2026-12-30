import { hashKey, matchQuery, useQueryClient, type QueryClient, type QueryKey } from '@tanstack/react-query'
import { useEffect } from 'react'

/** 服务端给出的失效时刻只是上界：稍微越过再回读，避免与服务端时钟在边界上竞争。 */
const FRESHNESS_RECHECK_SLACK_MS = 250

const coordinators = new WeakMap<QueryClient, Map<string, ReturnType<typeof createCoordinator>>>()

/** 同一查询前缀共享一个计时器。只要缓存或视图还引用已消费的截止点，重新挂载就不重复回读。 */
function createCoordinator(queryClient: QueryClient, queryKey: QueryKey) {
  const subscriptions = new Map<symbol, number>()
  const consumed = new Set<number>()
  let timer: ReturnType<typeof setTimeout> | undefined

  // 同一 scope 下不同首页可共享截止点；缓存和挂载视图都不再引用时才可回收。
  const cache = queryClient.getQueryCache()
  let stopWatching: (() => void) | undefined
  function prune() {
    const live = new Set(subscriptions.values())
    for (const [, data] of queryClient.getQueriesData<{ freshnessAt?: number | null }>({ queryKey })) {
      if (data?.freshnessAt != null) live.add(data.freshnessAt)
    }
    for (const deadline of consumed) {
      if (!live.has(deadline)) consumed.delete(deadline)
    }
    if (!consumed.size) {
      stopWatching?.()
      stopWatching = undefined
    }
  }

  function watchCache() {
    if (stopWatching || !cache.findAll({ queryKey }).length) return
    stopWatching = cache.subscribe(event => {
      if (event.type !== 'removed' && !(event.type === 'updated' && event.action.type === 'success')) return
      if (matchQuery({ queryKey }, event.query)) prune()
    })
  }

  function schedule() {
    clearTimeout(timer)
    timer = undefined
    let next = Infinity
    for (const deadline of subscriptions.values()) {
      if (!consumed.has(deadline)) {
        next = Math.min(next, deadline)
      }
    }
    if (!Number.isFinite(next)) {
      return
    }
    timer = setTimeout(() => {
      consumed.add(next)
      watchCache()
      schedule()
      void queryClient.invalidateQueries({ queryKey })
    }, Math.max(next + FRESHNESS_RECHECK_SLACK_MS - Date.now(), 0))
  }

  return {
    subscribe(deadline: number) {
      const token = Symbol()
      subscriptions.set(token, deadline)
      schedule()
      return () => {
        subscriptions.delete(token)
        if (stopWatching) prune()
        schedule()
      }
    },
  }
}

/**
 * 读模型的时效对账：`freshnessAt` 是服务端算出的最早可能变更时刻（环境连接租约到期、
 * 工具可领取时间或 Work 租约到期）。这些变化没有数据库写事件，所以只在该时刻安排一次回读，
 * 不轮询、也不维护客户端过期集合。
 *
 * 续租、换绑或卸载注销旧截止点；同一 QueryClient、查询 scope 的消费者共用定时器
 * 与已消费截止点，避免无变化时反复回读。不同 scope 不相互抑制。
 */
export function useReadModelFreshnessRecheck(
  queryKey: QueryKey,
  freshnessAt: number | null | undefined,
): void {
  const queryClient = useQueryClient()
  const scope = hashKey(queryKey)
  // 服务端 Instant 已是 epoch 毫秒。
  const deadline = freshnessAt
  useEffect(() => {
    if (deadline == null || !Number.isFinite(deadline)) {
      return
    }
    let scopes = coordinators.get(queryClient)
    if (!scopes) {
      scopes = new Map()
      coordinators.set(queryClient, scopes)
    }
    let coordinator = scopes.get(scope)
    if (!coordinator) {
      coordinator = createCoordinator(queryClient, JSON.parse(scope) as QueryKey)
      scopes.set(scope, coordinator)
    }
    return coordinator.subscribe(deadline)
  }, [deadline, queryClient, scope])
}
