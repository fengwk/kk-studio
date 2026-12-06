import {
  type BranchDraft,
} from '@/features/thread/thread-settings'
import { copyBranchDraft } from '@/features/thread/thread-commands-request'
import {
  hasMessageContent,
  partsKey,
  partsToMessageContents,
  trimMessageParts,
  type ComposerPart,
} from '@/features/thread/composer/composer-parts'
import type { HarnessThreadDTO } from '@/shared/api/generated/contracts'
import type { HarnessThreadTurnRequest } from '@/shared/api/harness-service'
import { createUuid } from '@/shared/lib/uuid'
import { getBuiltinModelSelection, isSameExecution } from '@/shared/api/contracts/ai-runtime'

/** Existing Thread message submission plus the local retry identity and recovery state. */
export interface CommandBatchPlan {
  turnRequest: HarnessThreadTurnRequest
  idempotencyKey: string
  identity: string
  targetDraft: BranchDraft
}

export function createCommandId(): string {
  return createUuid()
}

export function createStopRequestId(): string {
  return createUuid()
}

export function createDecisionId(): string {
  return createUuid()
}

export function buildMessageBatchPlan(options: {
  thread: HarnessThreadDTO
  effectiveBase: BranchDraft
  draft: BranchDraft
  parts: ComposerPart[]
  createCommandId?: () => string
  agentId?: string
  activeTurnId?: string | null
  explicitAgent?: boolean
}): CommandBatchPlan {
  const createId = options.createCommandId ?? createCommandId
  const payloadParts = trimMessageParts(options.parts)
  if (!hasMessageContent(payloadParts)) {
    throw new Error('A turn submission requires message content')
  }
  const contents = partsToMessageContents(payloadParts)
  if (contents.length === 0) {
    throw new Error('A turn submission requires non-empty contents')
  }
  const idempotencyKey = createId()
  const activeTurnId = options.activeTurnId
  const modelOverride = !options.explicitAgent && isSameExecution(options.draft.execution, options.effectiveBase.execution)
    ? null : getBuiltinModelSelection(options.draft.execution)
  if (!activeTurnId && !options.agentId) {
    throw new Error('A turn start requires an Agent ID')
  }
  const turnRequest: HarnessThreadTurnRequest = activeTurnId
    ? { turnId: activeTurnId, contents }
    : {
        expectedHeadEntryId: options.thread.headEntryId,
        agentId: options.agentId!,
        ...(modelOverride ? { modelOverride } : {}),
        contents,
      }
  return {
    turnRequest,
    idempotencyKey,
    identity: JSON.stringify({
      threadId: options.thread.threadId,
      turnRequest,
      branchDraft: options.draft,
      parts: partsKey(payloadParts),
    }),
    targetDraft: copyBranchDraft(options.draft),
  }
}
