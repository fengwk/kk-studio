import { createContext } from 'react'
import type { LocalSubagentDTO } from '@/shared/api/generated/contracts'

export interface LocalSubagents {
  items: readonly LocalSubagentDTO[]
  open: (subagent: LocalSubagentDTO) => void
}

/** 当前可见的原生子 Agent；没有提供者时卡片不显示查看入口。 */
export const LocalSubagentContext = createContext<LocalSubagents | null>(null)

/** 按启动它的工具调用或任务匹配；多次执行撞上同一原生标识时无法判断，不提供入口。 */
export function matchLocalSubagent(
  items: readonly LocalSubagentDTO[],
  { toolCallId, jobId }: { toolCallId?: string | null; jobId?: string | null },
): LocalSubagentDTO | null {
  const byCall = toolCallId ? items.filter(item => item.toolCallId === toolCallId) : []
  const found = byCall.length > 0 ? byCall : jobId ? items.filter(item => item.subagentId === jobId) : []
  return found.length === 1 ? found[0]! : null
}
