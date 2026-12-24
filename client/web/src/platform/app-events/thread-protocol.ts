import {
  ENTRY_TYPE_VALUES,
  EXECUTION_EXIT_KIND_VALUES,
  GENERATION_STATUS_VALUES,
  JOB_KIND_VALUES,
  JOB_STATUS_VALUES,
  TOOL_RESULT_STATUS_VALUES,
  THREAD_COMMAND_STATE_VALUES,
  THREAD_COMMAND_TYPE_VALUES,
  THREAD_EXECUTION_CONTROL_VALUES,
  THREAD_KIND_VALUES,
  THREAD_RUNTIME_STATUS_VALUES,
  TOOL_INVOCATION_STATUS_VALUES,
  TURN_END_OUTCOME_VALUES,
} from '@/shared/api/generated/contracts'
import type {
  HarnessActiveAssistantOutputDTO,
  HarnessActiveToolDTO,
  HarnessBranchSettingsDTO,
  HarnessCancelledInputDTO,
  HarnessExecutionExitDTO,
  HarnessExecutionSelectionDTO,
  HarnessGenerationFailureDTO,
  HarnessJobDTO,
  HarnessLocalRuntimeCapabilitiesDTO,
  HarnessSessionEntryDTO,
  HarnessStoppedThreadReceiptDTO,
  HarnessThreadCommandDTO,
  HarnessThreadDTO,
  HarnessThreadSnapshotDTO,
  HarnessThreadTreeNodeDTO,
  HarnessUsageCostDTO,
  ToolInvocationDTO,
} from '@/shared/api/generated/contracts'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { isRecord, nonBlank } from '@/shared/lib/value'
import {
  CANONICAL_DECIMAL,
  hasExactFields,
  hasOnlyFields,
  isTreeCursor,
  isUuidList,
  parseCursor,
} from './protocol-fields'

/** 契约类型的字段清单：契约增减字段或改变可选性时，清单不同步则编译失败。 */
type DtoFields<T> = { [K in keyof T]-?: object extends Pick<T, K> ? 'optional' : 'required' }

/** 只接受契约声明的字段，且必需字段齐全。 */
function hasDtoFields<T>(value: unknown, fields: DtoFields<T>): boolean {
  return isRecord(value)
    && hasOnlyFields(value, Object.keys(fields))
    && Object.entries(fields).every(([field, presence]) => presence === 'optional' || Object.hasOwn(value, field))
}

export function isThreadSnapshot(value: unknown, threadId: string): value is HarnessThreadSnapshotDTO {
  if (!isRecord(value) || !hasDtoFields<HarnessThreadSnapshotDTO>(value, {
    version: 'required', thread: 'required', activeTurnId: 'optional', currentActorId: 'optional',
    localRuntimeCapabilities: 'optional', baseEntryId: 'required', entries: 'required',
    queuedCommands: 'required', activeAssistantOutput: 'required', generationFailures: 'required',
    toolInvocations: 'required', jobs: 'required', stopReceipts: 'required',
    unconfirmedExecutions: 'required',
  })) {
    return false
  }
  const snapshot = value as unknown as HarnessThreadSnapshotDTO
  return typeof snapshot.version === 'string' && CANONICAL_DECIMAL.test(snapshot.version)
    && isThreadDTO(snapshot.thread, threadId, snapshot.version)
    && (snapshot.activeTurnId == null || isCanonicalUuid(snapshot.activeTurnId))
    && (snapshot.currentActorId == null || isCanonicalUuid(snapshot.currentActorId))
    && (snapshot.localRuntimeCapabilities == null || isLocalRuntimeCapabilities(snapshot.localRuntimeCapabilities))
    && (snapshot.baseEntryId === null || isCanonicalUuid(snapshot.baseEntryId))
    && Array.isArray(snapshot.jobs) && snapshot.jobs.every(isJob)
    && Array.isArray(snapshot.entries)
    && snapshot.entries.every(isThreadSnapshotEntry)
    && Array.isArray(snapshot.queuedCommands)
    && snapshot.queuedCommands.every(isThreadCommand)
    && Array.isArray(snapshot.generationFailures)
    && snapshot.generationFailures.every(isGenerationFailure)
    && Array.isArray(snapshot.toolInvocations)
    && snapshot.toolInvocations.every(isToolInvocation)
    && Array.isArray(snapshot.stopReceipts)
    && snapshot.stopReceipts.every(isStopReceipt)
    && Array.isArray(snapshot.unconfirmedExecutions)
    && snapshot.unconfirmedExecutions.every(isExecutionExit)
    && (snapshot.activeAssistantOutput === null || isActiveAssistantOutput(snapshot.activeAssistantOutput))
}

function isLocalRuntimeCapabilities(value: unknown): boolean {
  return isRecord(value) && hasDtoFields<HarnessLocalRuntimeCapabilitiesDTO>(value, {
    runtime: 'required', version: 'optional', steer: 'required', answer: 'required', compact: 'required',
    nativeAgent: 'required',
  })
    && typeof value.runtime === 'string' && value.runtime.length > 0
    && (value.version == null || (typeof value.version === 'string' && value.version.length > 0))
    && ['steer', 'answer', 'compact', 'nativeAgent'].every((field) => typeof value[field] === 'boolean')
}

function isExecutionSelectionDto(value: unknown): boolean {
  if (!isRecord(value) || !hasDtoFields<HarnessExecutionSelectionDTO>(value, {
    driver: 'required', settings: 'required', modelName: 'required',
  })) {
    return false
  }
  if (typeof value.driver !== 'string' || value.driver.length === 0
    || !isRecord(value.settings) || !nullableString(value.modelName)) {
    return false
  }
  const settings = value.settings
  if (value.driver === 'builtin') {
    return hasExactFields(settings, ['modelId', 'variant'])
      && isCanonicalUuid(settings.modelId)
      && (settings.variant === null || nonBlank(settings.variant))
  }
  if (value.driver === 'local') {
    const keys = Object.keys(settings)
    return keys.length > 0 && keys.every((key) => key === 'model' || key === 'effort')
      && keys.every((key) => nonBlank(settings[key]))
  }
  return true
}

function isBranchSettingsDto(value: unknown): boolean {
  if (!isRecord(value) || !hasDtoFields<HarnessBranchSettingsDTO>(value, {
    agentId: 'required', agentName: 'required', driver: 'required', execution: 'required',
    modelName: 'required', variant: 'required', agentEnvironmentName: 'optional',
  })) {
    return false
  }
  return isCanonicalUuid(value.agentId)
    && nullableString(value.agentName)
    && (value.driver === null || value.driver === 'builtin' || value.driver === 'local')
    && (value.execution === null || isExecutionSelectionDto(value.execution))
    && nullableString(value.modelName)
    && nullableString(value.variant)
    && (value.agentEnvironmentName == null || typeof value.agentEnvironmentName === 'string')
}

function isThreadDTO(value: unknown, threadId: string, version: string): boolean {
  if (!hasDtoFields<HarnessThreadDTO>(value, {
    agentEnvironmentName: 'optional', threadId: 'required', parentThreadId: 'required', name: 'required',
    sessionId: 'required', headEntryId: 'required', rootThreadId: 'required', yoloEnabled: 'required',
    nextCommandSequence: 'required', version: 'required', status: 'required', executionControl: 'required',
    branchSettings: 'required', contextWindow: 'required', createdAt: 'required', updatedAt: 'required',
  }) || !isRecord(value)) {
    return false
  }
  return value.threadId === threadId
    && value.version === version
    && isCanonicalUuid(value.threadId)
    && (value.parentThreadId === null || isCanonicalUuid(value.parentThreadId))
    && isCanonicalUuid(value.sessionId)
    && isCanonicalUuid(value.headEntryId)
    && isCanonicalUuid(value.rootThreadId)
    && typeof value.name === 'string'
    && (value.agentEnvironmentName == null || typeof value.agentEnvironmentName === 'string')
    && typeof value.yoloEnabled === 'boolean'
    && typeof value.nextCommandSequence === 'string'
    && CANONICAL_DECIMAL.test(value.nextCommandSequence)
    && THREAD_RUNTIME_STATUS_VALUES.includes(value.status as (typeof THREAD_RUNTIME_STATUS_VALUES)[number])
    && THREAD_EXECUTION_CONTROL_VALUES.includes(value.executionControl as (typeof THREAD_EXECUTION_CONTROL_VALUES)[number])
    && isBranchSettingsDto(value.branchSettings)
    && (value.contextWindow === null
      || (Number.isSafeInteger(value.contextWindow) && Number(value.contextWindow) > 0))
    && finiteNumber(value.createdAt)
    && finiteNumber(value.updatedAt)
}

function isThreadSnapshotEntry(value: unknown): boolean {
  if (!isRecord(value)) {
    return false
  }
  return hasDtoFields<HarnessSessionEntryDTO>(value, {
    entryId: 'required', sessionId: 'required', parentEntryId: 'required', entryType: 'required',
    payload: 'required', createdAt: 'required', usageCost: 'required',
  })
    && isCanonicalUuid(value.entryId)
    && isCanonicalUuid(value.sessionId)
    && (value.parentEntryId === null || isCanonicalUuid(value.parentEntryId))
    && ENTRY_TYPE_VALUES.includes(value.entryType as (typeof ENTRY_TYPE_VALUES)[number])
    && finiteNumber(value.createdAt)
    && (value.usageCost === null
      || (hasDtoFields<HarnessUsageCostDTO>(value.usageCost, {
        currency: 'required', amount: 'required', estimated: 'required',
      })
        && isRecord(value.usageCost)
        && typeof value.usageCost.currency === 'string'
        && typeof value.usageCost.amount === 'string'
        && typeof value.usageCost.estimated === 'boolean'))
}

function isThreadCommand(value: unknown): boolean {
  return hasDtoFields<HarnessThreadCommandDTO>(value, {
    threadId: 'required', sequence: 'required', type: 'required', state: 'required',
    idempotencyKey: 'required', payload: 'required', cancelledAt: 'required', createdAt: 'required',
  }) && isRecord(value)
    && isCanonicalUuid(value.threadId)
    && typeof value.sequence === 'string' && CANONICAL_DECIMAL.test(value.sequence)
    && THREAD_COMMAND_TYPE_VALUES.includes(value.type as (typeof THREAD_COMMAND_TYPE_VALUES)[number])
    && THREAD_COMMAND_STATE_VALUES.includes(value.state as (typeof THREAD_COMMAND_STATE_VALUES)[number])
    && typeof value.idempotencyKey === 'string'
    && (value.cancelledAt === null || finiteNumber(value.cancelledAt))
    && finiteNumber(value.createdAt)
}

function isGenerationFailure(value: unknown): boolean {
  return hasDtoFields<HarnessGenerationFailureDTO>(value, {
    generationId: 'required', turnStartEntryId: 'required', requestHeadEntryId: 'required',
    attempt: 'required', sequence: 'required', text: 'required', thinking: 'required',
    errorCode: 'required', errorMessage: 'required', failedAt: 'required', retryAt: 'required',
  }) && isRecord(value)
    && isCanonicalUuid(value.generationId)
    && isCanonicalUuid(value.turnStartEntryId)
    && isCanonicalUuid(value.requestHeadEntryId)
    && Number.isSafeInteger(value.attempt) && Number(value.attempt) > 0
    && typeof value.sequence === 'string' && CANONICAL_DECIMAL.test(value.sequence)
    && ['text', 'thinking', 'errorCode', 'errorMessage'].every((key) => typeof value[key] === 'string')
    && finiteNumber(value.failedAt) && finiteNumber(value.retryAt)
}

function isToolInvocation(value: unknown): boolean {
  return hasDtoFields<ToolInvocationDTO>(value, {
    id: 'required', threadId: 'required', turnStartEntryId: 'required', assistantEntryId: 'required',
    callIndex: 'required', status: 'required', attempt: 'required', toolCallId: 'required',
    queuedBehindToolCallId: 'required', toolName: 'required', rendererKey: 'required',
    environmentId: 'required', requiredEnvironmentId: 'required', requiredEnvironmentName: 'required',
    environmentWaitFreshnessAt: 'required', waitingForEnvironment: 'required', argumentsJson: 'required',
    approval: 'required', result: 'required', error: 'required', createdAt: 'required',
    updatedAt: 'required',
  }) && isRecord(value)
    && isCanonicalUuid(value.id) && isCanonicalUuid(value.threadId)
    && isCanonicalUuid(value.turnStartEntryId)
    && isCanonicalUuid(value.assistantEntryId) && Number.isSafeInteger(value.callIndex)
    && TOOL_INVOCATION_STATUS_VALUES.includes(value.status as (typeof TOOL_INVOCATION_STATUS_VALUES)[number])
    && Number.isSafeInteger(value.attempt) && Number(value.attempt) >= 0
    && typeof value.toolCallId === 'string' && nullableString(value.queuedBehindToolCallId)
    && typeof value.toolName === 'string' && typeof value.rendererKey === 'string'
    && nullableUuid(value.environmentId) && nullableUuid(value.requiredEnvironmentId)
    && nullableString(value.requiredEnvironmentName)
    && (value.environmentWaitFreshnessAt === null || finiteNumber(value.environmentWaitFreshnessAt))
    && typeof value.waitingForEnvironment === 'boolean' && typeof value.argumentsJson === 'string'
    && finiteNumber(value.createdAt) && finiteNumber(value.updatedAt)
}

function isStopReceipt(value: unknown): boolean {
  return hasDtoFields<HarnessStoppedThreadReceiptDTO>(value, {
    threadId: 'required', stopRequestId: 'required', stoppedTurnEndEntryId: 'required',
    cancelledCommandCount: 'required', cancelledInputs: 'required',
  }) && isRecord(value)
    && isCanonicalUuid(value.threadId) && isCanonicalUuid(value.stopRequestId)
    && nullableUuid(value.stoppedTurnEndEntryId)
    && Number.isSafeInteger(value.cancelledCommandCount) && Array.isArray(value.cancelledInputs)
    && value.cancelledInputs.every(isCancelledInput)
}

function isCancelledInput(value: unknown): boolean {
  return hasDtoFields<HarnessCancelledInputDTO>(value, {
    sequence: 'required', idempotencyKey: 'required', type: 'required', payload: 'required',
  })
    && isRecord(value)
    && typeof value.sequence === 'string' && CANONICAL_DECIMAL.test(value.sequence)
    && typeof value.idempotencyKey === 'string'
    && THREAD_COMMAND_TYPE_VALUES.includes(value.type as (typeof THREAD_COMMAND_TYPE_VALUES)[number])
}

function isExecutionExit(value: unknown): boolean {
  return hasDtoFields<HarnessExecutionExitDTO>(value, {
    executionId: 'required', kind: 'required', registeredAt: 'required', turnId: 'required',
    actorId: 'required', expectedVersion: 'required',
  })
    && isRecord(value) && isCanonicalUuid(value.executionId)
    && (value.turnId === null || isCanonicalUuid(value.turnId))
    && (value.actorId === null || isCanonicalUuid(value.actorId))
    && typeof value.expectedVersion === 'string' && CANONICAL_DECIMAL.test(value.expectedVersion)
    && EXECUTION_EXIT_KIND_VALUES.includes(value.kind as (typeof EXECUTION_EXIT_KIND_VALUES)[number])
    && finiteNumber(value.registeredAt)
}

function isActiveAssistantOutput(value: unknown): boolean {
  return hasDtoFields<HarnessActiveAssistantOutputDTO>(value, {
    generationId: 'required', turnStartEntryId: 'required', requestHeadEntryId: 'required',
    status: 'required', attempt: 'required', sequence: 'required', contents: 'required', error: 'required',
    resultEntryId: 'required', createdAt: 'required', updatedAt: 'required',
  }) && isRecord(value)
    && isCanonicalUuid(value.generationId) && isCanonicalUuid(value.turnStartEntryId)
    && isCanonicalUuid(value.requestHeadEntryId)
    && GENERATION_STATUS_VALUES.includes(value.status as (typeof GENERATION_STATUS_VALUES)[number])
    && Number.isSafeInteger(value.attempt) && Number(value.attempt) >= 0
    && typeof value.sequence === 'string' && CANONICAL_DECIMAL.test(value.sequence)
    && Array.isArray(value.contents) && value.contents.every(isActiveContent)
    && (value.error === null || (hasExactFields(value.error, ['code', 'message'])
      && isRecord(value.error) && typeof value.error.code === 'string' && typeof value.error.message === 'string'))
    && (value.resultEntryId === null || isCanonicalUuid(value.resultEntryId))
    && finiteNumber(value.createdAt) && finiteNumber(value.updatedAt)
}

function isActiveContent(value: unknown): boolean {
  if (!isRecord(value) || !hasOnlyFields(value, ['type', 'text', 'tool'])) return false
  if (value.type === 'text' || value.type === 'thinking') {
    return typeof value.text === 'string' && (value.tool == null)
  }
  if (value.type !== 'tool' || value.text != null || !isRecord(value.tool)) return false
  const tool = value.tool
  return hasDtoFields<HarnessActiveToolDTO>(tool, {
    toolCallId: 'required', toolName: 'required', rendererKey: 'required', argumentsJson: 'required',
    status: 'required', resultText: 'required', detailsJson: 'required',
  })
    && ['toolCallId', 'toolName', 'rendererKey', 'argumentsJson', 'detailsJson'].every((key) => typeof tool[key] === 'string')
    && (tool.status === null || TOOL_RESULT_STATUS_VALUES.includes(tool.status as typeof TOOL_RESULT_STATUS_VALUES[number]))
    && nullableString(tool.resultText)
}

function isJob(value: unknown): boolean {
  if (!isRecord(value) || !hasDtoFields<HarnessJobDTO>(value, {
    jobId: 'required', kind: 'required', status: 'required', title: 'required', toolCallId: 'required',
    agent: 'required', model: 'required', activity: 'required', waitingJobs: 'required', turns: 'required',
    toolCalls: 'required', childThreadId: 'required', startedAt: 'required', deadlineAt: 'required',
    stoppable: 'required',
  })) return false
  return typeof value.jobId === 'string' && typeof value.title === 'string'
    && JOB_KIND_VALUES.includes(value.kind as typeof JOB_KIND_VALUES[number])
    && JOB_STATUS_VALUES.includes(value.status as typeof JOB_STATUS_VALUES[number])
    && ['toolCallId', 'agent', 'model', 'activity'].every((key) => nullableString(value[key]))
    && ['waitingJobs', 'turns', 'toolCalls'].every((key) => value[key] === null || (Number.isSafeInteger(value[key]) && Number(value[key]) >= 0))
    && nullableUuid(value.childThreadId) && finiteNumber(value.startedAt)
    && (value.deadlineAt === null || finiteNumber(value.deadlineAt)) && typeof value.stoppable === 'boolean'
}

function finiteNumber(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value)
}

function nullableString(value: unknown): boolean {
  return value === null || typeof value === 'string'
}

function nullableUuid(value: unknown): boolean {
  return value === null || isCanonicalUuid(value)
}

function isThreadTreeNode(value: unknown): value is HarnessThreadTreeNodeDTO {
  if (!isRecord(value)) {
    return false
  }
  return hasDtoFields<HarnessThreadTreeNodeDTO>(value, {
    agentEnvironmentName: 'optional', threadId: 'required', headEntryId: 'required', version: 'required',
    currentActorId: 'required', kind: 'required', parentThreadId: 'required', name: 'required',
    agentId: 'required', agentName: 'required', driver: 'required', execution: 'required', modelName: 'required',
    variant: 'required', status: 'required', executionControl: 'required',
    turnCount: 'required', toolCallCount: 'required', outcome: 'required', updatedAt: 'required',
  })
    && isCanonicalUuid(value.threadId)
    && isCanonicalUuid(value.headEntryId)
    && parseCursor(value.version) != null
    && (value.currentActorId === null || isCanonicalUuid(value.currentActorId))
    && (value.parentThreadId === null || isCanonicalUuid(value.parentThreadId))
    && THREAD_KIND_VALUES.includes(value.kind as HarnessThreadTreeNodeDTO['kind'])
    && typeof value.name === 'string'
    && isCanonicalUuid(value.agentId)
    && nullableString(value.agentName)
    && (value.driver === null || value.driver === 'builtin' || value.driver === 'local')
    && (value.agentEnvironmentName == null || typeof value.agentEnvironmentName === 'string')
    && (value.execution === null || isExecutionSelectionDto(value.execution))
    && nullableString(value.modelName)
    && nullableString(value.variant)
    && THREAD_RUNTIME_STATUS_VALUES.includes(value.status as HarnessThreadTreeNodeDTO['status'])
    && THREAD_EXECUTION_CONTROL_VALUES.includes(
      value.executionControl as HarnessThreadTreeNodeDTO['executionControl'],
    )
    && Number.isSafeInteger(value.turnCount)
    && Number.isSafeInteger(value.toolCallCount)
    && (value.outcome === null
      || TURN_END_OUTCOME_VALUES.includes(
        value.outcome as NonNullable<HarnessThreadTreeNodeDTO['outcome']>,
      ))
    && typeof value.updatedAt === 'number'
    && Number.isFinite(value.updatedAt)
}

export interface ValidatedThreadTreeSnapshot {
  cursor: string
  nodes: HarnessThreadTreeNodeDTO[]
}

export interface ValidatedThreadTreeDelta {
  cursor: string
  fromCursor: string
  nodes: HarnessThreadTreeNodeDTO[]
  removedThreadIds: string[]
}

export function validateThreadTreeSnapshot(
  data: unknown,
  cursor: unknown,
): ValidatedThreadTreeSnapshot | null {
  if (!isTreeCursor(cursor) || !isRecord(data)) {
    return null
  }
  const nodes = data.nodes
  if (!Array.isArray(nodes) || !nodes.every(isThreadTreeNode)) {
    return null
  }
  if (!hasExactFields(data, ['nodes'])) {
    return null
  }
  return { cursor, nodes }
}

export function validateThreadTreeDelta(
  data: unknown,
  cursor: unknown,
): ValidatedThreadTreeDelta | null {
  if (!isTreeCursor(cursor) || !isRecord(data)) {
    return null
  }
  const nodes = data.nodes
  if (!Array.isArray(nodes) || !nodes.every(isThreadTreeNode)) {
    return null
  }
  if (
    !hasExactFields(data, ['fromCursor', 'nodes', 'removedThreadIds'])
    || !isTreeCursor(data.fromCursor)
    || data.fromCursor === cursor
    || !isUuidList(data.removedThreadIds)
  ) {
    return null
  }
  return {
    cursor,
    fromCursor: data.fromCursor,
    nodes,
    removedThreadIds: data.removedThreadIds,
  }
}

