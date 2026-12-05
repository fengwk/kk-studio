import type { SystemSettingsSectionsDTO } from '@/shared/api/contracts/system-settings'
import { assembleHttpStatusCodeList, IntegerListValidationError } from '@/shared/lib/integer-list'
import type {
  HarnessModelSelectionDTO,
  InvocationRetryBackoffStrategy,
  SystemSettingsUpdateDTO,
} from '@/shared/api/generated/contracts'

/** 前端 draft 的共享数字/文本基元。 */
type DraftNumericField = string

export interface PermissionRuleDraft {
  pattern: string
  action: string
}

/** 保序的 tool 权限分组：模型可见 tool name 或全局通配符 `*` + 该 key 下的有序规则数组。 */
export interface PermissionGroupDraft {
  tool: string
  rules: PermissionRuleDraft[]
}

interface SystemSettingsToolDraft {
  permission: PermissionGroupDraft[]
  maxOutputMib: DraftNumericField
  modelGatewayBusyRetryMillis: DraftNumericField
  toolGatewayOverloadRetryMillis: DraftNumericField
}

/** 可空的模型引用：modelName 为空串表示未设置；variant 为空串表示使用模型默认变体。 */
export interface ModelSelectionDraft {
  modelName: string
  variant: string
}

interface SystemSettingsAiRuntimeDraft {
  retryMaxRetries: DraftNumericField
  retryBackoffStrategy: string
  retryBaseDelayMillis: DraftNumericField
  retryMaxDelayMillis: DraftNumericField
  compactionModel: ModelSelectionDraft
  compactionKeepRecentTokens: DraftNumericField
  subagentMaxDepth: DraftNumericField
  subagentMaxConcurrency: DraftNumericField
  /** '' 表示不额外限制（无 cap）。 */
  subagentMaxTotalConcurrency: DraftNumericField
  subagentMaxTurns: DraftNumericField
  modelHttpRetryStatusCodes: (number | string)[]
}

interface SystemSettingsEnvironmentDraft {
  heartbeatTimeoutMillis: DraftNumericField
}

interface SystemSettingsBackendNetworkDraft {
  proxyUrl: string
  noProxyHosts: string
  allowedPrivateDestinations: string
}

interface SystemSettingsMuxDraft {
  stunUrls: string[]
}

interface SystemSettingsStorageMediaDraft {
  uploadExpiresSeconds: DraftNumericField
  s3PresignDefaultExpiresSeconds: DraftNumericField
  s3PresignMaxExpiresSeconds: DraftNumericField
  canvasMediaProcessTimeoutMillis: DraftNumericField
  thumbnailMaxDimension: DraftNumericField
  thumbnailQuality: DraftNumericField
  imageTier: string
  maxImagesPerRequest: DraftNumericField
  temporaryResourceTtlSeconds: DraftNumericField
  temporaryResourceCleanupIntervalSeconds: DraftNumericField
}

interface SystemSettingsAdvancedDraft {
  processorLeaseDurationMillis: DraftNumericField
  processorHeartbeatIntervalMillis: DraftNumericField
  threadResolveFailureDelayMillis: DraftNumericField
  modelDispatchBusyFallbackDelayMillis: DraftNumericField
  toolPreflightFailureDelayMillis: DraftNumericField
  toolDispatchBusyFallbackDelayMillis: DraftNumericField
  applicationEventQueueCapacity: DraftNumericField
  applicationEventMaxBytes: DraftNumericField
  applicationEventSendTimeoutMillis: DraftNumericField
  applicationEventHeartbeatIntervalMillis: DraftNumericField
  postgresqlWorkNotificationPollMillis: DraftNumericField
  postgresqlWorkReconnectBackoffMillis: DraftNumericField
}

export interface SystemSettingsSectionsDraft {
  tool: SystemSettingsToolDraft
  aiRuntime: SystemSettingsAiRuntimeDraft
  environment: SystemSettingsEnvironmentDraft
  backendNetwork: SystemSettingsBackendNetworkDraft
  mux: SystemSettingsMuxDraft
  storageMedia: SystemSettingsStorageMediaDraft
  advanced: SystemSettingsAdvancedDraft
}

/** 客户端 draft 校验失败原因；编辑器据此展示明确的双语错误。 */
export type DraftValidationReason =
  | 'blankToolName'
  | 'duplicateToolName'
  | 'blankPattern'
  | 'emptyNumericField'
  | 'httpStatusNotInteger'
  | 'httpStatusOutOfRange'
  | 'httpStatusDuplicate'

export class DraftValidationError extends Error {
  readonly reason: DraftValidationReason

  constructor(reason: DraftValidationReason) {
    super(reason)
    this.name = 'DraftValidationError'
    this.reason = reason
  }
}

/** 把 GET 权威聚合转成可编辑 draft：所有数值字段都保持为字符串（非有损），permission 展开为保序分组。 */
export function settingsSectionsToDraft(dto: SystemSettingsSectionsDTO): SystemSettingsSectionsDraft {
  const permission = Object.entries(dto.tool.permission).map(([tool, rules]) => ({
    tool,
    rules: rules.map((rule) => ({ pattern: rule.pattern, action: rule.action })),
  }))

  return {
    tool: {
      permission,
      maxOutputMib: String(dto.tool.maxOutputMib),
      modelGatewayBusyRetryMillis: dto.tool.modelGatewayBusyRetryMillis,
      toolGatewayOverloadRetryMillis: dto.tool.toolGatewayOverloadRetryMillis,
    },
    aiRuntime: aiRuntimeToDraft(dto.aiRuntime),
    environment: {
      heartbeatTimeoutMillis: dto.environment.heartbeatTimeoutMillis,
    },
    backendNetwork: {
      proxyUrl: dto.backendNetwork.proxyUrl ?? '',
      noProxyHosts: dto.backendNetwork.noProxyHosts,
      allowedPrivateDestinations: dto.backendNetwork.allowedPrivateDestinations,
    },
    mux: {
      stunUrls: [...dto.mux.stunUrls],
    },
    storageMedia: {
      uploadExpiresSeconds: dto.storageMedia.uploadExpiresSeconds,
      s3PresignDefaultExpiresSeconds: dto.storageMedia.s3PresignDefaultExpiresSeconds,
      s3PresignMaxExpiresSeconds: dto.storageMedia.s3PresignMaxExpiresSeconds,
      canvasMediaProcessTimeoutMillis: dto.storageMedia.canvasMediaProcessTimeoutMillis,
      thumbnailMaxDimension: String(dto.storageMedia.thumbnailMaxDimension),
      thumbnailQuality: String(dto.storageMedia.thumbnailQuality),
      imageTier: dto.storageMedia.imageTier,
      maxImagesPerRequest: String(dto.storageMedia.maxImagesPerRequest),
      temporaryResourceTtlSeconds: dto.storageMedia.temporaryResourceTtlSeconds,
      temporaryResourceCleanupIntervalSeconds:
        dto.storageMedia.temporaryResourceCleanupIntervalSeconds,
    },
    advanced: {
      processorLeaseDurationMillis: dto.advanced.processorLeaseDurationMillis,
      processorHeartbeatIntervalMillis: dto.advanced.processorHeartbeatIntervalMillis,
      threadResolveFailureDelayMillis: dto.advanced.threadResolveFailureDelayMillis,
      modelDispatchBusyFallbackDelayMillis: dto.advanced.modelDispatchBusyFallbackDelayMillis,
      toolPreflightFailureDelayMillis: dto.advanced.toolPreflightFailureDelayMillis,
      toolDispatchBusyFallbackDelayMillis: dto.advanced.toolDispatchBusyFallbackDelayMillis,
      applicationEventQueueCapacity: String(dto.advanced.applicationEventQueueCapacity),
      applicationEventMaxBytes: dto.advanced.applicationEventMaxBytes,
      applicationEventSendTimeoutMillis: dto.advanced.applicationEventSendTimeoutMillis,
      applicationEventHeartbeatIntervalMillis: dto.advanced.applicationEventHeartbeatIntervalMillis,
      postgresqlWorkNotificationPollMillis:
        dto.advanced.postgresqlWorkNotificationPollMillis,
      postgresqlWorkReconnectBackoffMillis: dto.advanced.postgresqlWorkReconnectBackoffMillis,
    },
  }
}

function aiRuntimeToDraft(
  dto: SystemSettingsSectionsDTO['aiRuntime'],
): SystemSettingsAiRuntimeDraft {
  return {
    retryMaxRetries: String(dto.retryMaxRetries),
    retryBackoffStrategy: dto.retryBackoffStrategy,
    retryBaseDelayMillis: dto.retryBaseDelayMillis,
    retryMaxDelayMillis: dto.retryMaxDelayMillis,
    compactionModel: {
      modelName: dto.compactionModel?.modelName ?? '',
      variant: dto.compactionModel?.variant ?? '',
    },
    compactionKeepRecentTokens: String(dto.compactionKeepRecentTokens),
    subagentMaxDepth: String(dto.subagentMaxDepth),
    subagentMaxConcurrency: String(dto.subagentMaxConcurrency),
    subagentMaxTotalConcurrency: String(dto.subagentMaxTotalConcurrency),
    subagentMaxTurns: String(dto.subagentMaxTurns),
    modelHttpRetryStatusCodes: [...dto.modelHttpRetryStatusCodes],
  }
}

/** 未设置模型时为 null；变体为空表示使用模型默认变体，wire 上省略。 */
function assembleModelSelection(selection: ModelSelectionDraft): HarnessModelSelectionDTO | null {
  const modelName = selection.modelName.trim()
  if (modelName === '') {
    return null
  }
  const variant = selection.variant.trim()
  return variant === '' ? { modelName } : { modelName, variant }
}

/** 把可编辑 draft 组装为 PUT 请求体；空/非法数字、空 tool 名、trim 后重复的 canonical tool 名与空 pattern 都会抛 {@link DraftValidationError}。 */
/**
 * 工具权限规则表：按 trim 后的工具名建对象。
 *
 * 空白工具名、trim 后重名（JSON 对象键会静默覆盖，造成规则丢失）与空白 pattern 都在这里拒绝。
 * Object.fromEntries 使用 CreateDataProperty 创建键；`__proto__` 是普通 own property，
 * 不会触发 Object.prototype 上的特殊 setter。
 */
function assemblePermissionMap(
  groups: PermissionGroupDraft[],
): Record<string, PermissionRuleDraft[]> {
  const entries = new Map<string, PermissionRuleDraft[]>()
  for (const group of groups) {
    const tool = group.tool.trim()
    if (tool === '') {
      throw new DraftValidationError('blankToolName')
    }
    if (entries.has(tool)) {
      throw new DraftValidationError('duplicateToolName')
    }
    entries.set(
      tool,
      group.rules.map((rule) => {
        const pattern = rule.pattern.trim()
        if (pattern === '') {
          throw new DraftValidationError('blankPattern')
        }
        return { pattern, action: rule.action }
      }),
    )
  }
  return Object.fromEntries(entries)
}

export function assembleSettingsUpdate(
  draft: SystemSettingsSectionsDraft,
  expectedVersion: string,
): SystemSettingsUpdateDTO {
  const permission = assemblePermissionMap(draft.tool.permission)

  return {
    tool: {
      permission,
      maxOutputMib: requiredInt(draft.tool.maxOutputMib),
      modelGatewayBusyRetryMillis: requiredLong(
        draft.tool.modelGatewayBusyRetryMillis,
      ),
      toolGatewayOverloadRetryMillis: requiredLong(
        draft.tool.toolGatewayOverloadRetryMillis,
      ),
    },
    aiRuntime: {
      retryMaxRetries: requiredInt(draft.aiRuntime.retryMaxRetries),
      retryBackoffStrategy:
        draft.aiRuntime.retryBackoffStrategy as InvocationRetryBackoffStrategy,
      retryBaseDelayMillis: requiredLong(draft.aiRuntime.retryBaseDelayMillis),
      retryMaxDelayMillis: requiredLong(draft.aiRuntime.retryMaxDelayMillis),
      compactionModel: assembleModelSelection(draft.aiRuntime.compactionModel),
      compactionKeepRecentTokens: requiredInt(draft.aiRuntime.compactionKeepRecentTokens),
      subagentMaxDepth: requiredInt(draft.aiRuntime.subagentMaxDepth),
      subagentMaxConcurrency: requiredInt(draft.aiRuntime.subagentMaxConcurrency),
      subagentMaxTotalConcurrency: requiredInt(
        draft.aiRuntime.subagentMaxTotalConcurrency,
      ),
      subagentMaxTurns: requiredInt(draft.aiRuntime.subagentMaxTurns),
      modelHttpRetryStatusCodes: assembleHttpStatusList(
        draft.aiRuntime.modelHttpRetryStatusCodes,
      ),
    },
    environment: {
      heartbeatTimeoutMillis: requiredLong(draft.environment.heartbeatTimeoutMillis),
    },
    backendNetwork: {
      proxyUrl: nullableText(draft.backendNetwork.proxyUrl),
      noProxyHosts: draft.backendNetwork.noProxyHosts.trim(),
      allowedPrivateDestinations: draft.backendNetwork.allowedPrivateDestinations,
    },
    mux: {
      stunUrls: [...draft.mux.stunUrls],
    },
    storageMedia: {
      uploadExpiresSeconds: requiredLong(draft.storageMedia.uploadExpiresSeconds),
      s3PresignDefaultExpiresSeconds: requiredLong(
        draft.storageMedia.s3PresignDefaultExpiresSeconds,
      ),
      s3PresignMaxExpiresSeconds: requiredLong(
        draft.storageMedia.s3PresignMaxExpiresSeconds,
      ),
      canvasMediaProcessTimeoutMillis: requiredLong(
        draft.storageMedia.canvasMediaProcessTimeoutMillis,
      ),
      thumbnailMaxDimension: requiredInt(draft.storageMedia.thumbnailMaxDimension),
      thumbnailQuality: requiredInt(draft.storageMedia.thumbnailQuality),
      imageTier: draft.storageMedia.imageTier,
      maxImagesPerRequest: requiredInt(draft.storageMedia.maxImagesPerRequest),
      temporaryResourceTtlSeconds: requiredLong(draft.storageMedia.temporaryResourceTtlSeconds),
      temporaryResourceCleanupIntervalSeconds: requiredLong(
        draft.storageMedia.temporaryResourceCleanupIntervalSeconds,
      ),
    },
    advanced: {
      processorLeaseDurationMillis: requiredLong(
        draft.advanced.processorLeaseDurationMillis,
      ),
      processorHeartbeatIntervalMillis: requiredLong(
        draft.advanced.processorHeartbeatIntervalMillis,
      ),
      threadResolveFailureDelayMillis: requiredLong(
        draft.advanced.threadResolveFailureDelayMillis,
      ),
      modelDispatchBusyFallbackDelayMillis: requiredLong(
        draft.advanced.modelDispatchBusyFallbackDelayMillis,
      ),
      toolPreflightFailureDelayMillis: requiredLong(
        draft.advanced.toolPreflightFailureDelayMillis,
      ),
      toolDispatchBusyFallbackDelayMillis: requiredLong(
        draft.advanced.toolDispatchBusyFallbackDelayMillis,
      ),
      applicationEventQueueCapacity: requiredInt(draft.advanced.applicationEventQueueCapacity),
      applicationEventMaxBytes: requiredLong(draft.advanced.applicationEventMaxBytes),
      applicationEventSendTimeoutMillis: requiredLong(
        draft.advanced.applicationEventSendTimeoutMillis,
      ),
      applicationEventHeartbeatIntervalMillis: requiredLong(
        draft.advanced.applicationEventHeartbeatIntervalMillis,
      ),
      postgresqlWorkNotificationPollMillis: requiredLong(
        draft.advanced.postgresqlWorkNotificationPollMillis,
      ),
      postgresqlWorkReconnectBackoffMillis: requiredLong(
        draft.advanced.postgresqlWorkReconnectBackoffMillis,
      ),
    },
    expectedVersion,
  }
}

function requiredLong(value: string): string {
  if (value.trim() === '' || !/^\d+$/u.test(value.trim())) {
    throw new DraftValidationError('emptyNumericField')
  }
  return value.trim()
}

function requiredInt(value: string): number {
  if (value.trim() === '' || !/^\d+$/u.test(value.trim())) {
    throw new DraftValidationError('emptyNumericField')
  }
  return parseInt(value.trim(), 10)
}

function nullableText(value: string): string | null {
  const trimmed = value.trim()
  return trimmed === '' ? null : trimmed
}

function assembleHttpStatusList(items: unknown): number[] {
  try {
    return assembleHttpStatusCodeList(items)
  } catch (err: unknown) {
    if (err instanceof IntegerListValidationError) {
      if (err.code === 'outOfRange') {
        throw new DraftValidationError('httpStatusOutOfRange')
      }
      if (err.code === 'duplicate') {
        throw new DraftValidationError('httpStatusDuplicate')
      }
    }
    throw new DraftValidationError('httpStatusNotInteger')
  }
}

const CUSTOM_ATOMIC_FIELD_PATHS = new Set([
  'tool.permission',
  'aiRuntime.compactionModel',
  'aiRuntime.modelHttpRetryStatusCodes',
])

/** 严格读取 draft 路径；schema renderer 不维护第二份 server field registry。 */
export function getDraftValue(draft: SystemSettingsSectionsDraft, path: string): unknown {
  const segments = splitPath(path)
  let current: unknown = draft
  for (const segment of segments) {
    if (!isObjectRecord(current) || !Object.prototype.hasOwnProperty.call(current, segment)) {
      throw new Error(`unknown system settings draft path: ${path}`)
    }
    current = current[segment]
  }
  return current
}

/** 严格按路径进行不可变写入；不存在的中间节点或字段会 fail closed。 */
export function setDraftValue(
  draft: SystemSettingsSectionsDraft,
  path: string,
  value: unknown,
): SystemSettingsSectionsDraft {
  const segments = splitPath(path)
  return setDraftValueAt(draft, segments, value, path) as SystemSettingsSectionsDraft
}

/** 递归枚举 draft leaf，两个 custom atomic leaf 与 schema 语义保持一致。 */
export function draftLeafPaths(draft: SystemSettingsSectionsDraft): string[] {
  const paths: string[] = []
  collectDraftLeaves(draft, '', paths)
  return paths
}

function setDraftValueAt(
  current: unknown,
  segments: string[],
  value: unknown,
  path: string,
): unknown {
  if (!isObjectRecord(current)) {
    throw new Error(`unknown system settings draft path: ${path}`)
  }
  const [segment, ...rest] = segments
  if (segment == null || !Object.prototype.hasOwnProperty.call(current, segment)) {
    throw new Error(`unknown system settings draft path: ${path}`)
  }
  if (rest.length === 0) {
    return { ...current, [segment]: value }
  }
  return {
    ...current,
    [segment]: setDraftValueAt(current[segment], rest, value, path),
  }
}

function collectDraftLeaves(value: unknown, prefix: string, paths: string[]): void {
  if (prefix !== '' && CUSTOM_ATOMIC_FIELD_PATHS.has(prefix)) {
    paths.push(prefix)
    return
  }
  if (!isObjectRecord(value)) {
    paths.push(prefix)
    return
  }
  for (const [key, child] of Object.entries(value)) {
    collectDraftLeaves(child, prefix === '' ? key : `${prefix}.${key}`, paths)
  }
}

function splitPath(path: string): string[] {
  const segments = path.split('.')
  if (path.trim() === '' || segments.some((segment) => segment === '')) {
    throw new Error(`invalid system settings draft path: ${path}`)
  }
  return segments
}

function isObjectRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}
