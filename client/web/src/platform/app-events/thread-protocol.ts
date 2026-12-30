import { isCanonicalUuid } from '@/shared/lib/uuid'
import { parseJobIdentity } from '@/shared/api/job-identity'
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
  EntryType,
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
import {
  hasOnlyFields,
  isFiniteNumber,
  isRecord,
  nonBlank,
} from '@/shared/lib/value'
import { isCanonicalPositiveSigned64, CANONICAL_DECIMAL } from '@/shared/lib/decimal'
import {
  hasExactFields,
  isTreeCursor,
  isBusinessIdList,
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
    thread: 'required', activeControlId: 'optional', currentActorId: 'optional',
    localRuntimeCapabilities: 'optional', baseEntryId: 'required', entries: 'required',
    queuedCommands: 'required', activeAssistantOutput: 'required', generationFailures: 'required',
    toolInvocations: 'required', jobs: 'required', stopReceipts: 'required',
    unconfirmedExecutions: 'required',
  })) {
    return false
  }
  const snapshot = value as unknown as HarnessThreadSnapshotDTO
  return isThreadDTO(snapshot.thread, threadId)
    && (snapshot.activeControlId == null || isCanonicalPositiveSigned64(snapshot.activeControlId))
    && (snapshot.currentActorId == null || isCanonicalPositiveSigned64(snapshot.currentActorId))
    && (snapshot.localRuntimeCapabilities == null || isLocalRuntimeCapabilities(snapshot.localRuntimeCapabilities))
    && (snapshot.baseEntryId === null || isCanonicalPositiveSigned64(snapshot.baseEntryId))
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
    runtime: 'required', version: 'optional', steer: 'required', answer: 'required', approvals: 'required', compact: 'required',
    nativeAgent: 'required',
  })
    && typeof value.runtime === 'string' && value.runtime.length > 0
    && (value.version == null || (typeof value.version === 'string' && value.version.length > 0))
    && ['steer', 'answer', 'approvals', 'compact', 'nativeAgent'].every((field) => typeof value[field] === 'boolean')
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
      && isCanonicalPositiveSigned64(settings.modelId)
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
  return isCanonicalPositiveSigned64(value.agentId)
    && nullableString(value.agentName)
    && (value.driver === null || value.driver === 'builtin' || value.driver === 'local')
    && (value.execution === null || isExecutionSelectionDto(value.execution))
    && nullableString(value.modelName)
    && nullableString(value.variant)
    && (value.agentEnvironmentName == null || typeof value.agentEnvironmentName === 'string')
}

function isThreadDTO(value: unknown, threadId: string): boolean {
  if (!hasDtoFields<HarnessThreadDTO>(value, {
    threadId: 'required', parentThreadId: 'required', name: 'required',
    sessionId: 'required', headEntryId: 'required', rootThreadId: 'required', yoloEnabled: 'required',
    version: 'required', status: 'required', executionControl: 'required',
    branchSettings: 'required', contextWindow: 'required', createdAt: 'required', updatedAt: 'required',
  }) || !isRecord(value)) {
    return false
  }
  return value.threadId === threadId
    && typeof value.version === 'string'
    && CANONICAL_DECIMAL.test(value.version)
    && isCanonicalPositiveSigned64(value.threadId)
    && (value.parentThreadId === null || isCanonicalPositiveSigned64(value.parentThreadId))
    && isCanonicalPositiveSigned64(value.sessionId)
    && isCanonicalPositiveSigned64(value.headEntryId)
    && isCanonicalPositiveSigned64(value.rootThreadId)
    && typeof value.name === 'string'
    && typeof value.yoloEnabled === 'boolean'
    && THREAD_RUNTIME_STATUS_VALUES.includes(value.status as (typeof THREAD_RUNTIME_STATUS_VALUES)[number])
    && THREAD_EXECUTION_CONTROL_VALUES.includes(value.executionControl as (typeof THREAD_EXECUTION_CONTROL_VALUES)[number])
    && isBranchSettingsDto(value.branchSettings)
    && (value.contextWindow === null
      || (Number.isSafeInteger(value.contextWindow) && Number(value.contextWindow) > 0))
    && isFiniteNumber(value.createdAt)
    && isFiniteNumber(value.updatedAt)
}

function isThreadSnapshotEntry(value: unknown): boolean {
  if (!isRecord(value)) {
    return false
  }
  return hasDtoFields<HarnessSessionEntryDTO>(value, {
    entryId: 'required', sessionId: 'required', parentEntryId: 'required', entryType: 'required',
    payload: 'required', createdAt: 'required', usageCost: 'required',
  })
    && isCanonicalPositiveSigned64(value.entryId)
    && isCanonicalPositiveSigned64(value.sessionId)
    && (value.parentEntryId === null || isCanonicalPositiveSigned64(value.parentEntryId))
    && ENTRY_TYPE_VALUES.includes(value.entryType as (typeof ENTRY_TYPE_VALUES)[number])
    && isBoundaryEntryPayload(value.entryType as EntryType, value.payload)
    && isFiniteNumber(value.createdAt)
    && (value.usageCost === null
      || (hasDtoFields<HarnessUsageCostDTO>(value.usageCost, {
        currency: 'required', amount: 'required', estimated: 'required',
      })
        && isRecord(value.usageCost)
        && typeof value.usageCost.currency === 'string'
        && typeof value.usageCost.amount === 'string'
        && typeof value.usageCost.estimated === 'boolean'))
}

const BOUNDARY_ENTRY_TYPES: ReadonlySet<EntryType> = new Set([
  'TURN_START', 'COMPACTION_START', 'COMPACTION_END', 'NATIVE_LAUNCH', 'NATIVE_TERMINAL',
])

// 执行边界只接受当前 wire 事实：拒绝私有 identity、旧 TURN_START 压缩形状与旧 close 引用。
function isBoundaryEntryPayload(entryType: EntryType, payload: unknown): boolean {
  if (!BOUNDARY_ENTRY_TYPES.has(entryType)) {
    return true
  }
  if (!isRecord(payload) || Object.hasOwn(payload, 'identity')) {
    return false
  }
  if (entryType === 'TURN_START') {
    return payload.reason !== 'COMPACTION' && !Object.hasOwn(payload, 'compaction')
  }
  if (entryType === 'COMPACTION_START') {
    return isRecord(payload.compaction)
  }
  if (entryType === 'NATIVE_LAUNCH') {
    return Array.isArray(payload.input)
  }
  if (entryType === 'NATIVE_TERMINAL') {
    return ['SUCCEEDED', 'FAILED', 'CANCELLED'].includes(payload.status as string)
      && Array.isArray(payload.unansweredInput)
  }
  return isCanonicalPositiveSigned64(payload.compactionStartEntryId) && !Object.hasOwn(payload, 'turnStartEntryId')
}

function isThreadCommand(value: unknown): boolean {
  return hasDtoFields<HarnessThreadCommandDTO>(value, {
    threadId: 'required', sequence: 'required', type: 'required', state: 'required',
    idempotencyKey: 'required', payload: 'required', cancelledAt: 'required', createdAt: 'required',
  }) && isRecord(value)
    && isCanonicalPositiveSigned64(value.threadId)
    && typeof value.sequence === 'string' && CANONICAL_DECIMAL.test(value.sequence)
    && THREAD_COMMAND_TYPE_VALUES.includes(value.type as (typeof THREAD_COMMAND_TYPE_VALUES)[number])
    && THREAD_COMMAND_STATE_VALUES.includes(value.state as (typeof THREAD_COMMAND_STATE_VALUES)[number])
    && typeof value.idempotencyKey === 'string'
    && (value.cancelledAt === null || isFiniteNumber(value.cancelledAt))
    && isFiniteNumber(value.createdAt)
}

function isGenerationFailure(value: unknown): boolean {
  return hasDtoFields<HarnessGenerationFailureDTO>(value, {
    generationId: 'required', turnStartEntryId: 'required', requestHeadEntryId: 'required',
    attempt: 'required', sequence: 'required', text: 'required', thinking: 'required',
    errorCode: 'required', errorMessage: 'required', failedAt: 'required', retryAt: 'required',
  }) && isRecord(value)
    && isCanonicalPositiveSigned64(value.generationId)
    && isCanonicalPositiveSigned64(value.turnStartEntryId)
    && isCanonicalPositiveSigned64(value.requestHeadEntryId)
    && Number.isSafeInteger(value.attempt) && Number(value.attempt) > 0
    && typeof value.sequence === 'string' && CANONICAL_DECIMAL.test(value.sequence)
    && ['text', 'thinking', 'errorCode', 'errorMessage'].every((key) => typeof value[key] === 'string')
    && isFiniteNumber(value.failedAt) && isFiniteNumber(value.retryAt)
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
    && isCanonicalPositiveSigned64(value.id) && isCanonicalPositiveSigned64(value.threadId)
    && isCanonicalPositiveSigned64(value.turnStartEntryId)
    && isCanonicalPositiveSigned64(value.assistantEntryId) && Number.isSafeInteger(value.callIndex)
    && TOOL_INVOCATION_STATUS_VALUES.includes(value.status as (typeof TOOL_INVOCATION_STATUS_VALUES)[number])
    && Number.isSafeInteger(value.attempt) && Number(value.attempt) >= 0
    && typeof value.toolCallId === 'string' && nullableString(value.queuedBehindToolCallId)
    && typeof value.toolName === 'string' && typeof value.rendererKey === 'string'
    && nullableBusinessId(value.environmentId) && nullableBusinessId(value.requiredEnvironmentId)
    && nullableString(value.requiredEnvironmentName)
    && (value.environmentWaitFreshnessAt === null || isFiniteNumber(value.environmentWaitFreshnessAt))
    && typeof value.waitingForEnvironment === 'boolean' && typeof value.argumentsJson === 'string'
    && isFiniteNumber(value.createdAt) && isFiniteNumber(value.updatedAt)
}

function isStopReceipt(value: unknown): boolean {
  return hasDtoFields<HarnessStoppedThreadReceiptDTO>(value, {
    threadId: 'required', stopRequestId: 'required', stopBoundaryEntryId: 'required',
    cancelledCommandCount: 'required', cancelledInputs: 'required',
  }) && isRecord(value)
    && isCanonicalPositiveSigned64(value.threadId) && isCanonicalUuid(value.stopRequestId)
    && nullableBusinessId(value.stopBoundaryEntryId)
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
    executionId: 'required', kind: 'required', registeredAt: 'required', controlId: 'required',
    actorId: 'required', expectedVersion: 'required',
  })
    && isRecord(value) && isCanonicalPositiveSigned64(value.executionId)
    && (value.controlId === null || isCanonicalPositiveSigned64(value.controlId))
    && (value.actorId === null || isCanonicalPositiveSigned64(value.actorId))
    && typeof value.expectedVersion === 'string' && CANONICAL_DECIMAL.test(value.expectedVersion)
    && EXECUTION_EXIT_KIND_VALUES.includes(value.kind as (typeof EXECUTION_EXIT_KIND_VALUES)[number])
    && isFiniteNumber(value.registeredAt)
}

function isActiveAssistantOutput(value: unknown): boolean {
  return hasDtoFields<HarnessActiveAssistantOutputDTO>(value, {
    generationId: 'required', turnStartEntryId: 'required', requestHeadEntryId: 'required',
    status: 'required', attempt: 'required', sequence: 'required', contents: 'required', error: 'required',
    resultEntryId: 'required', createdAt: 'required', updatedAt: 'required',
  }) && isRecord(value)
    && isCanonicalPositiveSigned64(value.generationId) && isCanonicalPositiveSigned64(value.turnStartEntryId)
    && isCanonicalPositiveSigned64(value.requestHeadEntryId)
    && GENERATION_STATUS_VALUES.includes(value.status as (typeof GENERATION_STATUS_VALUES)[number])
    && Number.isSafeInteger(value.attempt) && Number(value.attempt) >= 0
    && typeof value.sequence === 'string' && CANONICAL_DECIMAL.test(value.sequence)
    && Array.isArray(value.contents) && value.contents.every(isActiveContent)
    && (value.error === null || (hasExactFields(value.error, ['code', 'message'])
      && isRecord(value.error) && typeof value.error.code === 'string' && typeof value.error.message === 'string'))
    && (value.resultEntryId === null || isCanonicalPositiveSigned64(value.resultEntryId))
    && isFiniteNumber(value.createdAt) && isFiniteNumber(value.updatedAt)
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
    jobId: 'required', source: 'required', kind: 'required', status: 'required', title: 'required', toolCallId: 'required',
    agent: 'required', model: 'required', activity: 'required', waitingJobs: 'required', turns: 'required',
    toolCalls: 'required', childThreadId: 'required', startedAt: 'required', deadlineAt: 'required',
    stoppable: 'required',
  })) return false
  return parseJobIdentity(value.source, value.jobId) != null && typeof value.title === 'string'
    && JOB_KIND_VALUES.includes(value.kind as typeof JOB_KIND_VALUES[number])
    && JOB_STATUS_VALUES.includes(value.status as typeof JOB_STATUS_VALUES[number])
    && ['toolCallId', 'agent', 'model', 'activity'].every((key) => nullableString(value[key]))
    && ['waitingJobs', 'turns', 'toolCalls'].every((key) => value[key] === null || (Number.isSafeInteger(value[key]) && Number(value[key]) >= 0))
    && nullableBusinessId(value.childThreadId) && isFiniteNumber(value.startedAt)
    && (value.deadlineAt === null || isFiniteNumber(value.deadlineAt)) && typeof value.stoppable === 'boolean'
}

function nullableString(value: unknown): boolean {
  return value === null || typeof value === 'string'
}

function nullableBusinessId(value: unknown): boolean {
  return value === null || isCanonicalPositiveSigned64(value)
}

function isThreadTreeNode(value: unknown): value is HarnessThreadTreeNodeDTO {
  if (!isRecord(value)) {
    return false
  }
  return hasDtoFields<HarnessThreadTreeNodeDTO>(value, {
    agentEnvironmentName: 'optional', threadId: 'required', kind: 'required', parentThreadId: 'required',
    name: 'required', agentId: 'required', agentName: 'required', driver: 'required', execution: 'required',
    modelName: 'required', variant: 'required', status: 'required', executionControl: 'required',
    turnCount: 'required', toolCallCount: 'required', outcome: 'required', updatedAt: 'required',
  })
    && isCanonicalPositiveSigned64(value.threadId)
    && (value.parentThreadId === null || isCanonicalPositiveSigned64(value.parentThreadId))
    && THREAD_KIND_VALUES.includes(value.kind as HarnessThreadTreeNodeDTO['kind'])
    && typeof value.name === 'string'
    && isCanonicalPositiveSigned64(value.agentId)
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
    || !isBusinessIdList(data.removedThreadIds)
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
