/** Execution status is authoritative; WAITING keeps the same execution alive. */
export function isAcceptingExecutionInput(status?: string | null): boolean {
  return status === 'RUNNING' || status === 'WAITING'
}

export function isExecutionConverged(status?: string | null): boolean {
  return status === 'IDLE'
}

/** EXIT_PENDING 是“等待执行退出确认”的显式事实，不等同空闲或普通运行中。 */
export function isExitPendingStatus(status?: string | null): boolean {
  return status === 'EXIT_PENDING'
}

/** 所有非 IDLE 状态都仍有工作/待收敛事实；新增非空闲状态不得被误当空闲。 */
export function isThreadActiveStatus(status?: string | null): boolean {
  return status != null && status !== 'IDLE'
}
