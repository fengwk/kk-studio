import { modelOverrideOfExecution } from '@/shared/api/contracts/ai-runtime'
import type { BranchDraft } from '@/features/thread/thread-settings'
import {
  hasMessageContent,
  partsToMessageContents,
  trimMessageParts,
  type ComposerPart,
} from '@/features/thread/composer/composer-parts'
import type { HarnessModelOverrideDTO, HarnessThreadDTO } from '@/shared/api/generated/contracts'
import type { HarnessThreadTurnRequest } from '@/shared/api/harness-service'
import { createUuid } from '@/shared/lib/uuid'

/** The entire request identity: destination, immutable payload and idempotency key. */
export interface CommandBatchPlan {
  threadId: string
  turnRequest: HarnessThreadTurnRequest
  idempotencyKey: string
}

export function createStopRequestId(): string {
  return createUuid()
}

export function buildMessageBatchPlan(options: {
  thread: HarnessThreadDTO
  draft: BranchDraft
  parts: ComposerPart[]
  createCommandId?: () => string
  activeControlId?: string | null
}): CommandBatchPlan {
  const createId = options.createCommandId ?? createUuid
  const payloadParts = trimMessageParts(options.parts)
  if (!hasMessageContent(payloadParts)) {
    throw new Error('A turn submission requires message content')
  }
  const contents = partsToMessageContents(payloadParts)
  if (contents.length === 0) {
    throw new Error('A turn submission requires non-empty contents')
  }
  const idempotencyKey = createId()
  const activeControlId = options.activeControlId
  const modelOverride: HarnessModelOverrideDTO | undefined = activeControlId
    ? undefined
    : modelOverrideOfExecution(options.draft.execution)
  if (!activeControlId && !options.draft.agentId) {
    throw new Error('A turn start requires an Agent ID')
  }
  const turnRequest: HarnessThreadTurnRequest = activeControlId
    ? { controlId: activeControlId, contents }
    : {
        expectedHeadEntryId: options.thread.headEntryId,
        agentId: options.draft.agentId,
        ...(modelOverride ? { modelOverride } : {}),
        contents,
      }
  return { threadId: options.thread.threadId, turnRequest, idempotencyKey }
}
