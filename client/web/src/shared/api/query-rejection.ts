import type { QueryFunctionContext } from '@tanstack/react-query'
import { isTerminalClientError } from './client'

/**
 * 重新读取被服务端拒绝（例如失去访问权）时丢弃已加载的数据；临时失败保留它。
 * 两种失败都照常抛给 React Query。丢弃后只有下一次成功读取能恢复数据。
 */
export function dropDataOnRejection<T>(read: (signal: AbortSignal) => Promise<T>) {
  return async ({ client, queryKey, signal }: QueryFunctionContext): Promise<T> => {
    try {
      return await read(signal)
    } catch (failure) {
      if (!signal.aborted && isTerminalClientError(failure)) {
        // 保留查询和观察者：移除或重置查询会丢掉这次错误或触发重读，写入空列表则会冒充已知结果。
        client.getQueryCache().find({ queryKey, exact: true })
          ?.setState({ data: undefined, dataUpdatedAt: 0, status: 'pending', error: null })
      }
      throw failure
    }
  }
}
