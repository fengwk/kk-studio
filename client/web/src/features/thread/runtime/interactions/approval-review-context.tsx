/* eslint-disable react-refresh/only-export-components */
import { createContext, useCallback, useContext, useEffect, useRef, useState, type ReactNode } from 'react'

type RegisterApprovalCard = (toolInvocationId: string) => () => void

const ApprovalReviewIdsContext = createContext<ReadonlySet<string> | null>(null)
const ApprovalReviewRegisterContext = createContext<RegisterApprovalCard | null>(null)

/**
 * 本 pane 内“审批卡作为冻结审查唯一展示位”的精确调用集合。
 *
 * 集合只统计当前挂载的审批卡，由卡片自身登记与撤销：审批卡未加载、所在面板未渲染
 * 或已卸载时调用 ID 不在集合内，工具卡继续展示 diff。
 */
export function ApprovalReviewProvider({ children }: { children: ReactNode }) {
  const countsRef = useRef(new Map<string, number>())
  const [ids, setIds] = useState<ReadonlySet<string>>(() => new Set())
  const register = useCallback<RegisterApprovalCard>((toolInvocationId) => {
    const counts = countsRef.current
    counts.set(toolInvocationId, (counts.get(toolInvocationId) ?? 0) + 1)
    setIds(new Set(counts.keys()))
    return () => {
      const next = (counts.get(toolInvocationId) ?? 1) - 1
      if (next <= 0) counts.delete(toolInvocationId)
      else counts.set(toolInvocationId, next)
      setIds(new Set(counts.keys()))
    }
  }, [])
  return (
    <ApprovalReviewRegisterContext.Provider value={register}>
      <ApprovalReviewIdsContext.Provider value={ids}>
        {children}
      </ApprovalReviewIdsContext.Provider>
    </ApprovalReviewRegisterContext.Provider>
  )
}

/** 审批卡在挂载期间把自身调用 ID 登记为审查位，卸载时撤销。 */
export function useRegisterApprovalReview(toolInvocationId: string): void {
  const register = useContext(ApprovalReviewRegisterContext)
  useEffect(() => register?.(toolInvocationId), [register, toolInvocationId])
}

/** 该调用是否已在同一 pane 的审批卡里展示；没有 Provider 时永远为否。 */
export function useApprovalReviewVisibleElsewhere(toolInvocationId: string | undefined): boolean {
  const ids = useContext(ApprovalReviewIdsContext)
  return ids != null && toolInvocationId != null && ids.has(toolInvocationId)
}
