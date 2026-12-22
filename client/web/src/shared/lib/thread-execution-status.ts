/** Execution status is authoritative; WAITING keeps the same execution alive. */
export function isAcceptingExecutionInput(status?: string | null): boolean {
  return status === 'RUNNING' || status === 'WAITING'
}

export function isExecutionConverged(status?: string | null): boolean {
  return status === 'IDLE'
}
