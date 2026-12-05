import { copyExecutionSettings } from '@/shared/api/contracts/ai-runtime'
import type { BranchDraft } from '@/features/thread/thread-settings'
import { ApiError } from '@/shared/api/client'

export function copyBranchDraft(draft: BranchDraft): BranchDraft {
  return {
    ...draft,
    execution: {
      driver: draft.execution.driver,
      settings: copyExecutionSettings(draft.execution.settings),
    },
  }
}

export function isDefiniteAcceptanceFailure(error: unknown): boolean {
  if (error instanceof ApiError) {
    const status = error.status
    if (status === 408 || status === 429) {
      return false
    }
    return typeof status === 'number' && status >= 400 && status < 500
  }
  return false
}
