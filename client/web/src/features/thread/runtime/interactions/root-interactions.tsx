/* eslint-disable react-refresh/only-export-components */
import { createContext, useContext, type ReactNode } from 'react'
import { ApprovalReviewProvider } from '@/features/thread/runtime/interactions/approval-review-context'
import {
  useInteractionsController,
  type UseInteractionsControllerResult,
} from '@/features/thread/runtime/interactions/useInteractionsController'

const RootInteractionsContext = createContext<UseInteractionsControllerResult | null>(null)

/**
 * 执行根 pane 的交互供给：唯一持有 interaction controller，并汇总 pane 内实际挂载的
 * 审批卡调用 ID。
 *
 * 时间线（transcript）与根控制区是同一个 pane 下的兄弟节点，只有在这里包一层，
 * 工具卡才能知道「同一调用的审批卡就在这个 pane 里可见」。审批卡挂载时自行登记、
 * 卸载时撤销，未渲染卡片时工具卡继续保留 diff。
 */
export function RootInteractionsProvider({
  rootThreadId,
  children,
}: {
  /** 执行根：交互条目按该根过滤。 */
  rootThreadId: string
  children: ReactNode
}) {
  const interactions = useInteractionsController(rootThreadId)
  return (
    <RootInteractionsContext.Provider value={interactions}>
      <ApprovalReviewProvider>
        {children}
      </ApprovalReviewProvider>
    </RootInteractionsContext.Provider>
  )
}

/** 根控制区读取同一份交互条目；不在执行根 pane 内时没有可渲染的交互。 */
export function useRootInteractions(): UseInteractionsControllerResult | null {
  return useContext(RootInteractionsContext)
}
