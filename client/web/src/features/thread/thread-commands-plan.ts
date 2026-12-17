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
import type { HarnessModelOverrideDTO, HarnessThreadDTO } from '@/shared/api/generated/contracts'
import type { HarnessThreadTurnRequest } from '@/shared/api/harness-service'
import { createUuid } from '@/shared/lib/uuid'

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

function normalizeModelOverride(override?: HarnessModelOverrideDTO): HarnessModelOverrideDTO | undefined {
  if (override?.type === 'BUILTIN') {
    const modelName = override.modelName.trim()
    const variant = override.variant?.trim()
    return modelName ? { type: 'BUILTIN', modelName, ...(variant ? { variant } : {}) } : undefined
  }
  if (override?.type === 'LOCAL') {
    const model = override.model?.trim()
    const effort = override.effort?.trim()
    return model || effort ? { type: 'LOCAL', ...(model ? { model } : {}), ...(effort ? { effort } : {}) } : undefined
  }
}

export function buildMessageBatchPlan(options: {
  thread: HarnessThreadDTO
  draft: BranchDraft
  parts: ComposerPart[]
  createCommandId?: () => string
  agentId?: string
  activeTurnId?: string | null
  modelOverride?: HarnessModelOverrideDTO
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
  const modelOverride = activeTurnId ? undefined : normalizeModelOverride(options.modelOverride)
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
