import type { SystemSettingsSectionsDTO } from '@/shared/api/contracts/system-settings'
import type { SystemSettingsUpdateDTO } from '@/shared/api/generated/contracts'
import { assembleHttpStatusCodeList, IntegerListValidationError } from '@/shared/lib/integer-list'
import { isRecord } from '@/shared/lib/value'
import type {
  InvocationRetryBackoffStrategy,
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

interface SystemSettingsAiRuntimeDraft {
  retryMaxRetries: DraftNumericField
  retryBackoffStrategy: string
  retryBaseDelayMillis: DraftNumericField
  retryMaxDelayMillis: DraftNumericField
  compactionKeepRecentTokens: DraftNumericField
  subagentMaxDepth: DraftNumericField
  subagentMaxConcurrency: DraftNumericField
  /** 字符串草稿：'0' 表示不设上限；'' 是非法空值而非无限制，保存时按必填数值拒绝。 */
  subagentMaxTotalConcurrency: DraftNumericField
  jobWaitReminderMinutes: DraftNumericField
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
  daemonUdpPort: DraftNumericField
}

interface SystemSettingsStorageMediaDraft {
  uploadExpiresSeconds: DraftNumericField
  s3PresignDefaultExpiresSeconds: DraftNumericField
  s3PresignMaxExpiresSeconds: DraftNumericField
  mediaProcessTimeoutMillis: DraftNumericField
  thumbnailMaxDimension: DraftNumericField
  thumbnailQuality: DraftNumericField
  imageTier: string
  maxImagesPerRequest: DraftNumericField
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
  | 'muxUdpPortOutOfRange'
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
      daemonUdpPort: String(dto.mux.daemonUdpPort),
    },
    storageMedia: {
      uploadExpiresSeconds: dto.storageMedia.uploadExpiresSeconds,
      s3PresignDefaultExpiresSeconds: dto.storageMedia.s3PresignDefaultExpiresSeconds,
      s3PresignMaxExpiresSeconds: dto.storageMedia.s3PresignMaxExpiresSeconds,
      mediaProcessTimeoutMillis: dto.storageMedia.mediaProcessTimeoutMillis,
      thumbnailMaxDimension: String(dto.storageMedia.thumbnailMaxDimension),
      thumbnailQuality: String(dto.storageMedia.thumbnailQuality),
      imageTier: dto.storageMedia.imageTier,
      maxImagesPerRequest: String(dto.storageMedia.maxImagesPerRequest),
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
    compactionKeepRecentTokens: String(dto.compactionKeepRecentTokens),
    subagentMaxDepth: String(dto.subagentMaxDepth),
    subagentMaxConcurrency: String(dto.subagentMaxConcurrency),
    subagentMaxTotalConcurrency: String(dto.subagentMaxTotalConcurrency),
    jobWaitReminderMinutes: String(dto.jobWaitReminderMinutes),
    modelHttpRetryStatusCodes: [...dto.modelHttpRetryStatusCodes],
  }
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
      compactionKeepRecentTokens: requiredInt(draft.aiRuntime.compactionKeepRecentTokens),
      subagentMaxDepth: requiredInt(draft.aiRuntime.subagentMaxDepth),
      subagentMaxConcurrency: requiredInt(draft.aiRuntime.subagentMaxConcurrency),
      subagentMaxTotalConcurrency: requiredInt(
        draft.aiRuntime.subagentMaxTotalConcurrency,
      ),
      jobWaitReminderMinutes: requiredInt(draft.aiRuntime.jobWaitReminderMinutes),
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
      daemonUdpPort: requiredDaemonUdpPort(draft.mux.daemonUdpPort),
    },
    storageMedia: {
      uploadExpiresSeconds: requiredLong(draft.storageMedia.uploadExpiresSeconds),
      s3PresignDefaultExpiresSeconds: requiredLong(
        draft.storageMedia.s3PresignDefaultExpiresSeconds,
      ),
      s3PresignMaxExpiresSeconds: requiredLong(
        draft.storageMedia.s3PresignMaxExpiresSeconds,
      ),
      mediaProcessTimeoutMillis: requiredLong(
        draft.storageMedia.mediaProcessTimeoutMillis,
      ),
      thumbnailMaxDimension: requiredInt(draft.storageMedia.thumbnailMaxDimension),
      thumbnailQuality: requiredInt(draft.storageMedia.thumbnailQuality),
      imageTier: draft.storageMedia.imageTier,
      maxImagesPerRequest: requiredInt(draft.storageMedia.maxImagesPerRequest),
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
  // 先按 Java Integer 的上限校验，避免长数字串在转为 number 时舍入。
  const digits = value.trim().replace(/^0+(?=\d)/u, '')
  const max = '2147483647'
  if (digits.length > max.length || (digits.length === max.length && digits > max)) {
    throw new DraftValidationError('emptyNumericField')
  }
  return Number(digits)
}

function requiredDaemonUdpPort(value: string): number {
  const port = requiredInt(value)
  if (port > 65535) {
    throw new DraftValidationError('muxUdpPortOutOfRange')
  }
  return port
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
  'aiRuntime.modelHttpRetryStatusCodes',
])

/** 严格读取 draft 路径；schema renderer 不维护第二份 server field registry。 */
export function getDraftValue(draft: SystemSettingsSectionsDraft, path: string): unknown {
  const segments = splitPath(path)
  let current: unknown = draft
  for (const segment of segments) {
    if (!isRecord(current) || !Object.prototype.hasOwnProperty.call(current, segment)) {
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
  if (!isRecord(current)) {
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
  if (!isRecord(value)) {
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
