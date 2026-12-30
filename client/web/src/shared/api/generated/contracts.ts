/**
 * 由 Web 控制器签名与生产 HTTP Jackson 3 mapper 生成的全部传输契约；请勿手改。
 *
 * 生成器：web 测试源码 TsContractGenerator
 * 重新生成：scripts/dev/verify/generated-contracts/write.sh
 * 漂移门禁：TsContractArtifactTest（mvn verify 覆盖）
 */

export const inputLimits = {
  pricingPrecision: 64,
  pricingScale: 18,
  pricingRules: 128,
  configUrlChars: 2048,
  mcpServers: 128,
} as const

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO */
export interface AgentCreateDTO {
  description?: string | null
  driver: string
  environmentId?: string | null
  systemPrompt?: string | null
  defaultModelId?: string | null
  variant?: string | null
  tools: string[]
  cliPermissions: string[]
  subagentIds: string[]
  runtime?: string | null
  model?: string | null
  effort?: string | null
  nativeAgent?: string | null
  launchArgs: string[]
  name: string
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO */
export interface AgentDTO {
  id: string
  name: string
  description?: string | null
  driver: string
  environmentId?: string | null
  environmentName?: string | null
  environmentReady?: boolean | null
  systemPrompt?: string | null
  defaultModelId?: string | null
  variant?: string | null
  tools: string[]
  cliPermissions: string[]
  subagentIds: string[]
  runtime?: string | null
  model?: string | null
  effort?: string | null
  nativeAgent?: string | null
  launchArgs: string[]
  version: string
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.harness.api.session.AgentMessageRole */
export type AgentMessageRole =
  | 'USER'
  | 'ASSISTANT'
  | 'TOOL'

export const AGENT_MESSAGE_ROLE_VALUES: readonly AgentMessageRole[] = [
  'USER',
  'ASSISTANT',
  'TOOL',
]

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.AgentShareCliDTO */
export interface AgentShareCliDTO {
  cliPermissions: string[]
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO */
export interface AgentUpdateDTO {
  description?: string | null
  driver: string
  environmentId?: string | null
  systemPrompt?: string | null
  defaultModelId?: string | null
  variant?: string | null
  tools: string[]
  cliPermissions: string[]
  subagentIds: string[]
  runtime?: string | null
  model?: string | null
  effort?: string | null
  nativeAgent?: string | null
  launchArgs: string[]
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.BranchDeleteDTO */
export interface BranchDeleteDTO {
  confirmation: string
  lastBranch: boolean
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceAgentDTO */
export interface ChatSpaceAgentDTO {
  id: string
  ownerId: string
  cliAvailable: boolean
  cliPermissions: string[]
  name: string
  description?: string | null
  driver: string
  runtime?: string | null
  environmentId?: string | null
  environmentName?: string | null
  environmentReady?: boolean | null
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceBranchCreateDTO */
export interface ChatSpaceBranchCreateDTO {
  title: string
  expectedHeadEntryId?: string | null
  turnEndEntryId?: string | null
  agentId: string
  contents: HarnessUserMessageContentDTO[]
  useCurrentFiles: boolean
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceCreateDTO */
export interface ChatSpaceCreateDTO {
  title: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceDTO */
export interface ChatSpaceDTO {
  id: string
  title: string
  ownerUserId: string
  version: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceDeleteDTO */
export interface ChatSpaceDeleteDTO {
  name: string
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.platform.orchestration.ChatSpaceDirectoryInputs.User */
export interface ChatSpaceDirectoryInputsUser {
  id: string
  username: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceEnvironmentDTO */
export interface ChatSpaceEnvironmentDTO {
  id: string
  name: string
  ownerId: string
  status: EnvironmentStatus
  statusExpiresAt?: number | null
  capabilities: EnvironmentCapabilityDTO[]
}

/** Java：fun.fengwk.kkstudio.studio.ChatSpaceForks.Created */
export interface ChatSpaceForksCreated {
  sessionId: string
  threadId: string
}

/** Java：fun.fengwk.kkstudio.studio.ChatSpaceForks.Request */
export interface ChatSpaceForksRequest {
  sourceSessionId: string
  sourceThreadId: string
  turnEndEntryId: string
  title: string
  environmentId: string
  cwd?: string | null
  workspaceMode: WorkspaceMode
  groupId?: string | null
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceGroupCreateDTO */
export interface ChatSpaceGroupCreateDTO {
  parentId?: string | null
  name: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceGroupCreatedDTO */
export interface ChatSpaceGroupCreatedDTO {
  id: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceGroupPatchDTO */
export interface ChatSpaceGroupPatchDTO {
  name: string
  expectedName: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceGroupPositionDTO */
export interface ChatSpaceGroupPositionDTO {
  parentId?: string | null
  expectedParentId?: string | null
  beforeId?: string | null
  afterId?: string | null
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceMemberDTO */
export interface ChatSpaceMemberDTO {
  userId: string
  username?: string | null
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpacePatchDTO */
export interface ChatSpacePatchDTO {
  title: string
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDTO */
export interface ChatSpaceScheduleDTO {
  id: string
  chatSpaceId?: string | null
  title: string
  message: string
  enabled: boolean
  trigger: ScheduleTriggerDTO
  timeZone: string
  ownerUserId: string
  agentId: string
  target: ChatSpaceScheduleTargetDTO
  nextDueAt?: number | null
  version: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDraftDTO */
export interface ChatSpaceScheduleDraftDTO {
  title: string
  message: string
  enabled: boolean
  trigger: ScheduleTriggerDTO
  timeZone: string
  agentId: string
  target: ChatSpaceScheduleTargetDTO
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceSchedulePatchDTO */
export interface ChatSpaceSchedulePatchDTO {
  expectedVersion: string
  title?: string | null
  message?: string | null
  enabled?: boolean | null
  trigger?: ScheduleTriggerDTO | null
  timeZone?: string | null
  agentId?: string | null
  target?: ChatSpaceScheduleTargetDTO | null
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleRunDTO */
export interface ChatSpaceScheduleRunDTO {
  id: string
  scheduledAt: number
  startedAt?: number | null
  actorUserId: string
  result: ChatSpaceScheduleRunResult
  reason?: string | null
  outputThreadId?: string | null
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleRunPageDTO */
export interface ChatSpaceScheduleRunPageDTO {
  items: ChatSpaceScheduleRunDTO[]
  olderCursor?: string | null
}

/** Java：fun.fengwk.kkstudio.studio.schedule.ScheduleRunOutcome */
export type ChatSpaceScheduleRunResult =
  | 'SUBMITTED'
  | 'SKIPPED'
  | 'NOT_SUBMITTED'

export const CHAT_SPACE_SCHEDULE_RUN_RESULT_VALUES: readonly ChatSpaceScheduleRunResult[] = [
  'SUBMITTED',
  'SKIPPED',
  'NOT_SUBMITTED',
]

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleTargetDTO */
export interface ChatSpaceScheduleTargetDTO {
  type: ChatSpaceScheduleTargetType
  spaceId?: string | null
  threadId?: string | null
  groupId?: string | null
  environmentId?: string | null
  cwd?: string | null
  workspaceMode?: WorkspaceMode | null
}

/** Java：fun.fengwk.kkstudio.studio.schedule.ScheduleTargetType */
export type ChatSpaceScheduleTargetType =
  | 'NEW_SESSION'
  | 'CONTINUE'
  | 'BRANCH'

export const CHAT_SPACE_SCHEDULE_TARGET_TYPE_VALUES: readonly ChatSpaceScheduleTargetType[] = [
  'NEW_SESSION',
  'CONTINUE',
  'BRANCH',
]

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionCreateDTO */
export interface ChatSpaceSessionCreateDTO {
  title: string
  groupId?: string | null
  environmentId: string
  cwd?: string | null
  workspaceMode: WorkspaceMode
  agentId: string
  contents?: HarnessUserMessageContentDTO[] | null
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionCreatedDTO */
export interface ChatSpaceSessionCreatedDTO {
  sessionId: string
  threadId: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionPatchDTO */
export interface ChatSpaceSessionPatchDTO {
  title: string
  expectedTitle: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionPositionDTO */
export interface ChatSpaceSessionPositionDTO {
  groupId?: string | null
  expectedGroupId?: string | null
  beforeId?: string | null
  afterId?: string | null
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceThreadPatchDTO */
export interface ChatSpaceThreadPatchDTO {
  name: string
  expectedName: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceThreadWorkspaceDTO */
export interface ChatSpaceThreadWorkspaceDTO {
  mode: WorkspaceMode
  cwd: string
  commit?: string | null
  unavailableReason?: string | null
  rebuildable: boolean
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceTransferDTO */
export interface ChatSpaceTransferDTO {
  userId: string
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO */
export interface ChatSpaceTreeDTO {
  groups: ChatSpaceTreeGroup[]
  sessions: ChatSpaceTreeSession[]
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO.Group */
export interface ChatSpaceTreeGroup {
  id: string
  parentId?: string | null
  name: string
  position: number
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO.Session */
export interface ChatSpaceTreeSession {
  id: string
  groupId?: string | null
  position: number
  title: string
  threads: ChatSpaceTreeThread[]
  environmentId: string
  workspaceMode: WorkspaceMode
  cwd?: string | null
  createdByUserId: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO.Thread */
export interface ChatSpaceTreeThread {
  id: string
  title: string
  cwd: string
  headEntryId: string
  canCompare: boolean
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceWorkspaceCapabilityDTO */
export interface ChatSpaceWorkspaceCapabilityDTO {
  available: boolean
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceWorkspaceCheckpointDTO */
export interface ChatSpaceWorkspaceCheckpointDTO {
  commit?: string | null
  unavailableReason?: string | null
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceWorkspaceRebuildDTO */
export interface ChatSpaceWorkspaceRebuildDTO {
  confirmation?: string | null
}

/** Java：fun.fengwk.kkstudio.studio.dto.ChatSpaceWorkspaceRebuildPreviewDTO */
export interface ChatSpaceWorkspaceRebuildPreviewDTO {
  confirmation: string
  threadId: string
  sessionId: string
  environmentId: string
  cwd: string
  reason: string
  threads: string[]
}

/** Java：fun.fengwk.kkstudio.platform.account.dto.CliConfirmationDTO.Approved */
export interface CliConfirmationApproved {
  confirmation: string
}

/** Java：fun.fengwk.kkstudio.platform.account.dto.CliConfirmationDTO */
export interface CliConfirmationDTO {
  operation: string
  targetId: string
  name: string
  recipientId?: string | null
  lastBranch?: boolean | null
  expiresAt: number
}

/** Java：fun.fengwk.kkstudio.platform.account.dto.CliConfirmationDTO.Request */
export interface CliConfirmationRequest {
  name: string
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportDTO */
export interface ConfigSyncExportDTO {
  yaml: string
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportRequestDTO */
export interface ConfigSyncExportRequestDTO {
  items: ConfigSyncRef[]
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportCheckDTO */
export interface ConfigSyncImportCheckDTO {
  created: ConfigSyncRef[]
  conflicts: ConfigSyncRef[]
  skipped: ConfigSyncSkipped[]
  credentialsRequired: ConfigSyncRef[]
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportCheckRequestDTO */
export interface ConfigSyncImportCheckRequestDTO {
  yaml: string
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportRequestDTO */
export interface ConfigSyncImportRequestDTO {
  yaml: string
  allowPartial?: boolean | null
  keepExisting?: boolean | null
  confirmedConflicts?: ConfigSyncRef[] | null
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportResultDTO */
export interface ConfigSyncImportResultDTO {
  imported: ConfigSyncRef[]
  skipped: ConfigSyncSkipped[]
  credentialsRequired: ConfigSyncRef[]
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncInventoryDTO */
export interface ConfigSyncInventoryDTO {
  items: ConfigSyncItem[]
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncItem */
export interface ConfigSyncItem {
  kind: ConfigSyncKind
  name: string
  dependencies: ConfigSyncRef[]
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind */
export type ConfigSyncKind =
  | 'providers'
  | 'models'
  | 'agents'
  | 'mcpServers'
  | 'skillPackages'
  | 'environments'
  | 'plugins'

export const CONFIG_SYNC_KIND_VALUES: readonly ConfigSyncKind[] = [
  'providers',
  'models',
  'agents',
  'mcpServers',
  'skillPackages',
  'environments',
  'plugins',
]

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef */
export interface ConfigSyncRef {
  kind: ConfigSyncKind
  name: string
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped */
export interface ConfigSyncSkipped {
  kind: ConfigSyncKind
  name: string
  reason: string
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSystemSettingsImportRequestDTO */
export interface ConfigSyncSystemSettingsImportRequestDTO {
  yaml: string
}

/** Java：fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSystemSettingsImportResultDTO */
export interface ConfigSyncSystemSettingsImportResultDTO {
  version: string
}

/** Java：fun.fengwk.kkstudio.platform.account.dto.CreateStudioUserRequestDTO */
export interface CreateStudioUserRequestDTO {
  username: string
  password: string
  role: StudioRole
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.DaemonLocalAgentConfiguration */
export interface DaemonLocalAgentConfiguration {
  maxConcurrentSessions: number
}

/** Java：fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem */
export type DaemonOperatingSystem =
  | 'windows'
  | 'wsl'
  | 'linux'
  | 'macos'

export const DAEMON_OPERATING_SYSTEM_VALUES: readonly DaemonOperatingSystem[] = [
  'windows',
  'wsl',
  'linux',
  'macos',
]

/** Java：fun.fengwk.kkstudio.harness.api.history.EntryType */
export type EntryType =
  | 'ROOT'
  | 'SYSTEM'
  | 'TURN_START'
  | 'MESSAGE'
  | 'MODEL_ATTEMPT_FAILURE'
  | 'NATIVE_COMPACTION'
  | 'CUSTOM_MESSAGE'
  | 'ASSISTANT_ERROR'
  | 'ASSISTANT_ABORTED'
  | 'COMPACTION_START'
  | 'COMPACTION_END'
  | 'COMPACTION'
  | 'TURN_END'
  | 'NOTIFICATION'
  | 'SETTINGS'
  | 'STOP'
  | 'NATIVE_LAUNCH'
  | 'NATIVE_TERMINAL'

export const ENTRY_TYPE_VALUES: readonly EntryType[] = [
  'ROOT',
  'SYSTEM',
  'TURN_START',
  'MESSAGE',
  'MODEL_ATTEMPT_FAILURE',
  'NATIVE_COMPACTION',
  'CUSTOM_MESSAGE',
  'ASSISTANT_ERROR',
  'ASSISTANT_ABORTED',
  'COMPACTION_START',
  'COMPACTION_END',
  'COMPACTION',
  'TURN_END',
  'NOTIFICATION',
  'SETTINGS',
  'STOP',
  'NATIVE_LAUNCH',
  'NATIVE_TERMINAL',
]

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindCodeDTO */
export interface EnvironmentBindCodeDTO {
  code: string
  expiresAt: number
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindCodeRequestDTO */
export interface EnvironmentBindCodeRequestDTO {
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindResponseDTO */
export interface EnvironmentBindResponseDTO {
  environmentId: string
  environmentName: string
  daemonToken: string
  studioPublicKey: string
  deploymentId: string
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCapabilityDTO */
export interface EnvironmentCapabilityDTO {
  name: string
  enabled: boolean
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentConfigurationProblemDTO */
export interface EnvironmentConfigurationProblemDTO {
  capability: string
  version: string
  code: string
  field?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO */
export interface EnvironmentCreateDTO {
  name: string
  note?: string | null
  daemonConfig: EnvironmentDefinitionDTO
  mcpServerIds: string[]
  skillPackageIds: string[]
  variables?: Record<string, SecretUpdate> | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO */
export interface EnvironmentDTO {
  id: string
  name: string
  note?: string | null
  relayOnly: boolean
  daemonConfig: EnvironmentDefinitionDTO
  mcpServerIds: string[]
  skillPackageIds: string[]
  status: EnvironmentStatus
  variables: Record<string, boolean>
  statusExpiresAt: number | null
  lastSeenAt?: number | null
  operatingSystem?: DaemonOperatingSystem | null
  timeZone?: string | null
  userName?: string | null
  homeDirectory?: string | null
  daemonVersion?: string | null
  configurationProblems: EnvironmentConfigurationProblemDTO[]
  capabilities: EnvironmentCapabilityDTO[]
  version: string
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDefinitionDTO */
export interface EnvironmentDefinitionDTO {
  bashExecutable?: string | null
  proxyUrl?: string | null
  builtinAgentsMdPaths: string[]
  localAgent?: DaemonLocalAgentConfiguration | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventDTO */
export interface EnvironmentEventDTO {
  occurredAt: number
  level: EnvironmentEventLevel
  type: EnvironmentEventType
  message: string
}

/** Java：fun.fengwk.kkstudio.platform.environment.registry.EnvironmentEventLevel */
export type EnvironmentEventLevel =
  | 'INFO'
  | 'WARN'

export const ENVIRONMENT_EVENT_LEVEL_VALUES: readonly EnvironmentEventLevel[] = [
  'INFO',
  'WARN',
]

/** Java：fun.fengwk.kkstudio.platform.environment.registry.EnvironmentEventType */
export type EnvironmentEventType =
  | 'CONNECTING'
  | 'READY'
  | 'DISCONNECTED'
  | 'UPDATE_FAILED'

export const ENVIRONMENT_EVENT_TYPE_VALUES: readonly EnvironmentEventType[] = [
  'CONNECTING',
  'READY',
  'DISCONNECTED',
  'UPDATE_FAILED',
]

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO */
export interface EnvironmentIdeChangeDirectoryDTO {
  browserSessionId: string
  bindingEpoch: string
  expectedDaemonInstanceId: string
  directory: string
}

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO */
export interface EnvironmentIdeCloseViewDTO {
  browserSessionId: string
  bindingEpoch: string
  expectedDaemonInstanceId: string
  discard: boolean
}

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO.Create */
export interface EnvironmentIdeOpenViewCreate {
  action: 'create'
  browserSessionId: string
  eventNodeId: string
  connectionId: string
  claimId: string
  intentRevision: string
  directory?: string | null
}

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO.Resume */
export interface EnvironmentIdeOpenViewResume {
  action: 'resume'
  browserSessionId: string
  eventNodeId: string
  connectionId: string
  claimId: string
  intentRevision: string
  expectedDaemonInstanceId: string
  expectedBindingEpoch: string
}

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO.Recover */
export interface EnvironmentIdeOpenViewRecover {
  action: 'recover'
  browserSessionId: string
  eventNodeId: string
  connectionId: string
  claimId: string
  intentRevision: string
  originalClaimId: string
  originalEventNodeId: string
  originalConnectionId: string
  expectedDaemonInstanceId?: string | null
  expectedBindingEpoch?: string | null
}

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO */
export type EnvironmentIdeOpenViewDTO =
  | EnvironmentIdeOpenViewCreate
  | EnvironmentIdeOpenViewResume
  | EnvironmentIdeOpenViewRecover

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeP2pDTO */
export interface EnvironmentIdeP2pDTO {
  stunUrls: string[]
}

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO */
export interface EnvironmentIdeViewBindingDTO {
  browserSessionId: string
  bindingEpoch: string
  expectedDaemonInstanceId: string
}

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO */
export interface EnvironmentIdeViewDTO {
  viewId: string
  environmentId: string
  browserSessionId: string
  eventNodeId: string
  connectionId: string
  claimId: string
  daemonInstanceId: string
  daemonPublicKey: string | null
  p2p: EnvironmentIdeP2pDTO | null
  bindingEpoch: string
  directory?: string | null
  workspacePath: string
  state: EnvironmentIdeViewState
  requiresResume: boolean
  entryUrl: string | null
}

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewState */
export type EnvironmentIdeViewState =
  | 'OPEN'
  | 'CLOSING'

export const ENVIRONMENT_IDE_VIEW_STATE_VALUES: readonly EnvironmentIdeViewState[] = [
  'OPEN',
  'CLOSING',
]

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentLocalRuntimeDTO */
export interface EnvironmentLocalRuntimeDTO {
  runtime: string
  version: string
  installed: boolean
  supported: boolean
  nativeAgent: boolean
  permissionMode?: string | null
  probeFailed: boolean
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeConfigurationDTO */
export interface EnvironmentRuntimeConfigurationDTO {
  appliedVersion?: string | null
  proxyUrl?: string | null
  error?: EnvironmentRuntimeConfigurationErrorDTO | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeConfigurationErrorDTO */
export interface EnvironmentRuntimeConfigurationErrorDTO {
  version: string
  code: string
  field?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeDTO */
export interface EnvironmentRuntimeDTO {
  daemonVersion: string
  update: EnvironmentUpdateProgressDTO | null
  configuration: EnvironmentRuntimeConfigurationDTO
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeStatusDTO */
export interface EnvironmentRuntimeStatusDTO {
  revision: string
  status: EnvironmentRuntimeDTO
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus */
export type EnvironmentStatus =
  | 'CONNECTING'
  | 'READY'
  | 'OFFLINE'

export const ENVIRONMENT_STATUS_VALUES: readonly EnvironmentStatus[] = [
  'CONNECTING',
  'READY',
  'OFFLINE',
]

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateCommandStatus */
export type EnvironmentUpdateCommandStatus =
  | 'CURRENT'
  | 'IN_PROGRESS'
  | 'SENT_UNCONFIRMED'

export const ENVIRONMENT_UPDATE_COMMAND_STATUS_VALUES: readonly EnvironmentUpdateCommandStatus[] = [
  'CURRENT',
  'IN_PROGRESS',
  'SENT_UNCONFIRMED',
]

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO */
export interface EnvironmentUpdateDTO {
  expectedVersion: string
  note?: string | null
  relayOnly: boolean
  daemonConfig: EnvironmentDefinitionDTO
  mcpServerIds: string[]
  skillPackageIds: string[]
  variables?: Record<string, SecretUpdate> | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateProgressDTO */
export interface EnvironmentUpdateProgressDTO {
  targetVersion: string
  downloadedBytes: string
  totalBytes: string | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateStartDTO */
export interface EnvironmentUpdateStartDTO {
  runtimeStatus: EnvironmentRuntimeStatusDTO
  commandStatus: EnvironmentUpdateCommandStatus
}

/** Java：fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind */
export type ExecutionExitKind =
  | 'DRIVER'
  | 'TOOL'
  | 'REMOTE'
  | 'LOCAL_EXECUTION'
  | 'JOB'

export const EXECUTION_EXIT_KIND_VALUES: readonly ExecutionExitKind[] = [
  'DRIVER',
  'TOOL',
  'REMOTE',
  'LOCAL_EXECUTION',
  'JOB',
]

/** Java：fun.fengwk.kkstudio.harness.api.generation.GenerationStatus */
export type GenerationStatus =
  | 'READY'
  | 'RUNNING'
  | 'WAITING_RETRY'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'
  | 'BLOCKED'

export const GENERATION_STATUS_VALUES: readonly GenerationStatus[] = [
  'READY',
  'RUNNING',
  'WAITING_RETRY',
  'SUCCEEDED',
  'FAILED',
  'CANCELLED',
  'BLOCKED',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessActiveAssistantOutputDTO */
export interface HarnessActiveAssistantOutputDTO {
  generationId: string
  turnStartEntryId: string
  requestHeadEntryId: string
  status: GenerationStatus
  attempt: number
  sequence: string
  contents: HarnessAgentMessageContentDTO[]
  error: HarnessAssistantErrorDTO | null
  resultEntryId: string | null
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessActiveToolDTO */
export interface HarnessActiveToolDTO {
  toolCallId: string
  toolName: string
  rendererKey: string
  argumentsJson: string
  status: ToolResultStatus | null
  resultText: string | null
  detailsJson: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessActorThreadDTO */
export interface HarnessActorThreadDTO {
  threadId: string
  name: string
  status: ThreadRuntimeStatus
  currentActorId?: string | null
  chatSpaceId: string
  chatSpaceName: string
  updatedAt: number
  lastExecution: HarnessLastExecutionDTO | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessAgentMessageContentDTO */
export interface HarnessAgentMessageContentDTO {
  type: HarnessAgentMessageContentType
  text?: string | null
  tool?: HarnessActiveToolDTO | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessAgentMessageContentDTO.Type */
export type HarnessAgentMessageContentType =
  | 'text'
  | 'thinking'
  | 'tool'

export const HARNESS_AGENT_MESSAGE_CONTENT_TYPE_VALUES: readonly HarnessAgentMessageContentType[] = [
  'text',
  'thinking',
  'tool',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessAssistantErrorDTO */
export interface HarnessAssistantErrorDTO {
  code: string
  message: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessBranchSettingsDTO */
export interface HarnessBranchSettingsDTO {
  agentId: string
  agentName: string | null
  driver: string | null
  execution: HarnessExecutionSelectionDTO | null
  modelName: string | null
  variant: string | null
  agentEnvironmentName?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessCancelledInputDTO */
export interface HarnessCancelledInputDTO {
  sequence: string
  idempotencyKey: string
  type: ThreadCommandType
  payload: unknown
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessExecutionAbandonDTO */
export interface HarnessExecutionAbandonDTO {
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessExecutionExitDTO */
export interface HarnessExecutionExitDTO {
  executionId: string
  kind: ExecutionExitKind
  registeredAt: number
  controlId: string | null
  actorId: string | null
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.HarnessExecutionSelectionDTO */
export interface HarnessExecutionSelectionDTO {
  driver: string
  settings: unknown
  modelName: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessGenerationFailureDTO */
export interface HarnessGenerationFailureDTO {
  generationId: string
  turnStartEntryId: string
  requestHeadEntryId: string
  attempt: number
  sequence: string
  text: string
  thinking: string
  errorCode: string
  errorMessage: string
  failedAt: number
  retryAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessImageInputTier */
export type HarnessImageInputTier =
  | '720P'
  | '1080P'
  | 'ORIGINAL'

export const HARNESS_IMAGE_INPUT_TIER_VALUES: readonly HarnessImageInputTier[] = [
  '720P',
  '1080P',
  'ORIGINAL',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessJobCancelDTO */
export interface HarnessJobCancelDTO {
  controlId: string
  source: JobSource
  jobId: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessJobDTO */
export interface HarnessJobDTO {
  jobId: string
  source: JobSource
  kind: JobKind
  status: JobStatus
  title: string
  toolCallId: string | null
  agent: string | null
  model: string | null
  activity: string | null
  waitingJobs: number | null
  turns: number | null
  toolCalls: number | null
  childThreadId: string | null
  startedAt: number
  deadlineAt: number | null
  stoppable: boolean
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessLastExecutionDTO */
export interface HarnessLastExecutionDTO {
  turnStartEntryId: string
  endEntryId: string
  outcome: TurnEndOutcome
  endedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessLocalModelDTO */
export interface HarnessLocalModelDTO {
  id: string
  displayName: string | null
  providerId: string | null
  providerName: string | null
  effortLevels: string[]
  defaultEffort: string | null
  isDefault: boolean
  disabledReason: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessLocalModelsDTO */
export interface HarnessLocalModelsDTO {
  kind: HarnessLocalModelsKind
  models: HarnessLocalModelDTO[]
  detail: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessLocalModelsDTO.Kind */
export type HarnessLocalModelsKind =
  | 'OK'
  | 'UNAUTHENTICATED'
  | 'UNSUPPORTED'

export const HARNESS_LOCAL_MODELS_KIND_VALUES: readonly HarnessLocalModelsKind[] = [
  'OK',
  'UNAUTHENTICATED',
  'UNSUPPORTED',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessLocalRuntimeCapabilitiesDTO */
export interface HarnessLocalRuntimeCapabilitiesDTO {
  runtime: string
  version?: string | null
  steer: boolean
  answer: boolean
  approvals: boolean
  compact: boolean
  nativeAgent: boolean
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessManualCompactionDTO */
export interface HarnessManualCompactionDTO {
  available: boolean
  disabledReason: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelOverrideDTO.BuiltinDTO */
export interface HarnessModelOverrideBuiltinDTO {
  type: 'BUILTIN'
  modelId: string
  variant?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelOverrideDTO.LocalDTO */
export interface HarnessModelOverrideLocalDTO {
  type: 'LOCAL'
  model?: string | null
  effort?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelOverrideDTO */
export type HarnessModelOverrideDTO =
  | HarnessModelOverrideBuiltinDTO
  | HarnessModelOverrideLocalDTO

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessProviderRequestPreviewDTO */
export interface HarnessProviderRequestPreviewDTO {
  recordedAt: number
  modelName?: string | null
  sourceHeadEntryId: string
  messages: HarnessRequestSummaryMessageDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryDTO */
export interface HarnessRequestSummaryDTO {
  messages: HarnessRequestSummaryMessageDTO[] | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryMessageDTO */
export interface HarnessRequestSummaryMessageDTO {
  role: AgentMessageRole
  contentCount: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessSessionEntryDTO */
export interface HarnessSessionEntryDTO {
  entryId: string
  sessionId: string
  parentEntryId: string | null
  entryType: EntryType
  payload: unknown
  createdAt: number
  usageCost: HarnessUsageCostDTO | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessStoppedThreadReceiptDTO */
export interface HarnessStoppedThreadReceiptDTO {
  threadId: string
  stopRequestId: string
  stopBoundaryEntryId: string | null
  cancelledCommandCount: number
  cancelledInputs: HarnessCancelledInputDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessSystemSectionDTO */
export interface HarnessSystemSectionDTO {
  text: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCommandDTO */
export interface HarnessThreadCommandDTO {
  threadId: string
  sequence: string
  type: ThreadCommandType
  state: ThreadCommandState
  idempotencyKey: string
  payload: unknown
  cancelledAt: number | null
  createdAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactDTO */
export interface HarnessThreadCompactDTO {
  expectedHeadEntryId?: string | null
  controlId?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactResultDTO */
export interface HarnessThreadCompactResultDTO {
  thread: HarnessThreadDTO
  controlId: string
  compactionStartEntryId: string
  childThreadId: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO */
export interface HarnessThreadDTO {
  threadId: string
  parentThreadId: string | null
  name: string
  sessionId: string
  headEntryId: string
  rootThreadId: string
  yoloEnabled: boolean
  version: string
  status: ThreadRuntimeStatus
  executionControl: ThreadExecutionControl
  branchSettings: HarnessBranchSettingsDTO
  contextWindow: number | null
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO */
export interface HarnessThreadSnapshotDTO {
  thread: HarnessThreadDTO
  activeControlId?: string | null
  currentActorId?: string | null
  localRuntimeCapabilities?: HarnessLocalRuntimeCapabilitiesDTO | null
  baseEntryId: string | null
  entries: HarnessSessionEntryDTO[]
  queuedCommands: HarnessThreadCommandDTO[]
  activeAssistantOutput: HarnessActiveAssistantOutputDTO | null
  generationFailures: HarnessGenerationFailureDTO[]
  toolInvocations: ToolInvocationDTO[]
  jobs: HarnessJobDTO[]
  stopReceipts: HarnessStoppedThreadReceiptDTO[]
  unconfirmedExecutions: HarnessExecutionExitDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopDTO */
export interface HarnessThreadStopDTO {
  controlId: string
  stopRequestId: string
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO */
export interface HarnessThreadStopResultDTO {
  status: HarnessThreadStopResultStatus
  thread: HarnessThreadDTO
  stoppedThreads: HarnessStoppedThreadReceiptDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO.Status */
export type HarnessThreadStopResultStatus =
  | 'STOPPED'
  | 'REPLAYED'

export const HARNESS_THREAD_STOP_RESULT_STATUS_VALUES: readonly HarnessThreadStopResultStatus[] = [
  'STOPPED',
  'REPLAYED',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStreamCatchupDTO */
export interface HarnessThreadStreamCatchupDTO {
  invocationId: string
  attempt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO */
export interface HarnessThreadTreeNodeDTO {
  agentEnvironmentName?: string | null
  threadId: string
  kind: ThreadKind
  parentThreadId: string | null
  name: string
  agentId: string
  agentName: string | null
  driver: string | null
  execution: HarnessExecutionSelectionDTO | null
  modelName: string | null
  variant: string | null
  status: ThreadRuntimeStatus
  executionControl: ThreadExecutionControl
  turnCount: number
  toolCallCount: number
  outcome: TurnEndOutcome | null
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadYoloUpdateDTO */
export interface HarnessThreadYoloUpdateDTO {
  controlId?: string | null
  yoloEnabled: boolean
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessToolApprovalDTO */
export interface HarnessToolApprovalDTO {
  controlId: string
  decision: HarnessToolApprovalDecision
  decisionId: string
  reason?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessToolApprovalDTO.Decision */
export type HarnessToolApprovalDecision =
  | 'ALLOW'
  | 'DENY'

export const HARNESS_TOOL_APPROVAL_DECISION_VALUES: readonly HarnessToolApprovalDecision[] = [
  'ALLOW',
  'DENY',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessToolInputDTO.Answer */
export interface HarnessToolInputAnswer {
  type: 'ANSWER'
  submissionId: string
  controlId: string
  questionId: string
  answers: (string[])[]
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessToolInputDTO.Decline */
export interface HarnessToolInputDecline {
  type: 'DECLINE'
  submissionId: string
  controlId: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessToolInputDTO */
export type HarnessToolInputDTO =
  | HarnessToolInputAnswer
  | HarnessToolInputDecline

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessToolInputResultDTO */
export interface HarnessToolInputResultDTO {
  threadId: string
  toolInvocationId: string
  submissionId: string
  actorId: string
  acceptedAt: number
  materialized: boolean
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnReceiptDTO */
export interface HarnessTurnReceiptDTO {
  sessionId: string
  threadId: string
  commandSequence: string
  controlId: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnSubmissionDTO */
export interface HarnessTurnSubmissionDTO {
  expectedHeadEntryId?: string | null
  agentId?: string | null
  modelOverride?: HarnessModelOverrideDTO | null
  controlId?: string | null
  contents: HarnessUserMessageContentDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessUsageCostDTO */
export interface HarnessUsageCostDTO {
  currency: string
  amount: string
  estimated: boolean
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TextDTO */
export interface HarnessUserMessageContentTextDTO {
  type: 'TEXT'
  text: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.AttachmentDTO */
export interface HarnessUserMessageContentAttachmentDTO {
  type: 'ATTACHMENT'
  uploadId: string
  imageTier?: HarnessImageInputTier | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TempAttachmentDTO */
export interface HarnessUserMessageContentTempAttachmentDTO {
  type: 'TEMP_ATTACHMENT'
  receiptId: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.ResourceDTO */
export interface HarnessUserMessageContentResourceDTO {
  type: 'RESOURCE'
  fileToken: string
  name: string
  preview?: string | null
  imageTier?: HarnessImageInputTier | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO */
export type HarnessUserMessageContentDTO =
  | HarnessUserMessageContentTextDTO
  | HarnessUserMessageContentAttachmentDTO
  | HarnessUserMessageContentTempAttachmentDTO
  | HarnessUserMessageContentResourceDTO

/** Java：fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage */
export interface HostDirectoryPage {
  path: string
  parent: string
  roots: string[]
  directories: string[]
  hasMore: boolean
}

/** Java：fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery */
export interface HostDirectoryQuery {
  path?: string | null
  after?: string | null
}

/** Java：fun.fengwk.kkstudio.ide.dto.IdeRecoveryEntryDTO */
export interface IdeRecoveryEntryDTO {
  key: string
  version: string
  createdAt: string
  complete: boolean
  documents: number
}

/** Java：fun.fengwk.kkstudio.ide.dto.IdeRecoveryRequestDTO */
export interface IdeRecoveryRequestDTO {
  cursor: string
  key: string
  version: string
  document: number
  offset: number
  delete: boolean
}

/** Java：fun.fengwk.kkstudio.ide.dto.IdeRecoveryResponseDTO */
export interface IdeRecoveryResponseDTO {
  entries: IdeRecoveryEntryDTO[]
  cursor: string
  path: string
  content: string
  more: boolean
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.ImageInputSettingsDTO */
export interface ImageInputSettingsDTO {
  maxImagesPerRequest: number
}

/** Java：fun.fengwk.kkstudio.web.environment.InstalledSkillDTO */
export interface InstalledSkillDTO {
  id: string
  name: string
  sha256: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO.Input */
export interface InteractionInput {
  type: 'INPUT'
  toolInvocationId: string
  threadId: string
  sessionId: string
  rootThreadId: string
  spaceId: string
  toolCallId: string
  toolName: string
  argumentsJson: string
  createdAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO.LocalQuestion */
export interface InteractionLocalQuestion {
  type: 'LOCAL_QUESTION'
  interactionId: string
  threadId: string
  sessionId: string
  rootThreadId: string
  spaceId: string
  controlId: string
  runId: string
  questionId: string
  answerStatus: InteractionLocalQuestionAnswerStatus
  answerRequestId?: string | null
  argumentsJson: string
  createdAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO.LocalApproval */
export interface InteractionLocalApproval {
  type: 'LOCAL_APPROVAL'
  interactionId: string
  threadId: string
  sessionId: string
  rootThreadId: string
  spaceId: string
  controlId: string
  runId: string
  approvalId: string
  toolCallId?: string | null
  toolName: string
  argumentsJson: string
  action: unknown
  truncated: boolean
  reason?: string | null
  subagent: boolean
  errorCode?: string | null
  createdAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO.Approval */
export interface InteractionApproval {
  type: 'APPROVAL'
  toolInvocationId: string
  threadId: string
  sessionId: string
  rootThreadId: string
  spaceId: string
  toolCallId: string
  toolName: string
  argumentsJson: string
  approval?: unknown | null
  queuedSameFileCount: number
  createdAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO.EnvironmentWait */
export interface InteractionEnvironmentWait {
  type: 'ENVIRONMENT_WAIT'
  rootThreadId: string
  spaceId: string
  environmentId: string
  environmentName: string
  waitingCount: number
  createdAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO */
export type InteractionDTO =
  | InteractionInput
  | InteractionLocalQuestion
  | InteractionLocalApproval
  | InteractionApproval
  | InteractionEnvironmentWait

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO.LocalQuestion.AnswerStatus */
export type InteractionLocalQuestionAnswerStatus =
  | 'UNANSWERED'
  | 'PENDING'
  | 'UNKNOWN'
  | 'REJECTED'

export const INTERACTION_LOCAL_QUESTION_ANSWER_STATUS_VALUES: readonly InteractionLocalQuestionAnswerStatus[] = [
  'UNANSWERED',
  'PENDING',
  'UNKNOWN',
  'REJECTED',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO */
export interface InteractionPageDTO {
  items: InteractionDTO[]
  nextCursor?: string | null
  freshnessAt?: number | null
}

/** Java：fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy */
export type InvocationRetryBackoffStrategy =
  | 'FIXED'
  | 'EXPONENTIAL'

export const INVOCATION_RETRY_BACKOFF_STRATEGY_VALUES: readonly InvocationRetryBackoffStrategy[] = [
  'FIXED',
  'EXPONENTIAL',
]

/** Java：fun.fengwk.kkstudio.harness.api.job.JobKind */
export type JobKind =
  | 'SUBAGENT'
  | 'SHELL'
  | 'OTHER'

export const JOB_KIND_VALUES: readonly JobKind[] = [
  'SUBAGENT',
  'SHELL',
  'OTHER',
]

/** Java：fun.fengwk.kkstudio.harness.api.job.JobSource */
export type JobSource =
  | 'KK'
  | 'NATIVE'

export const JOB_SOURCE_VALUES: readonly JobSource[] = [
  'KK',
  'NATIVE',
]

/** Java：fun.fengwk.kkstudio.harness.api.job.JobStatus */
export type JobStatus =
  | 'RUNNING'
  | 'STOPPING'
  | 'COMPLETED'
  | 'FAILED'
  | 'TIMED_OUT'
  | 'CANCELLED'
  | 'UNKNOWN'

export const JOB_STATUS_VALUES: readonly JobStatus[] = [
  'RUNNING',
  'STOPPING',
  'COMPLETED',
  'FAILED',
  'TIMED_OUT',
  'CANCELLED',
  'UNKNOWN',
]

/** Java：fun.fengwk.kkstudio.platform.harness.local.LocalAnswerReceiptDTO */
export interface LocalAnswerReceiptDTO {
  requestId: string
  questionId: string
  status: LocalAnswerReceiptStatus
  resultCode?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.local.LocalAnswerReceiptDTO.Status */
export type LocalAnswerReceiptStatus =
  | 'PENDING'
  | 'UNKNOWN'
  | 'ACCEPTED'
  | 'REJECTED'

export const LOCAL_ANSWER_RECEIPT_STATUS_VALUES: readonly LocalAnswerReceiptStatus[] = [
  'PENDING',
  'UNKNOWN',
  'ACCEPTED',
  'REJECTED',
]

/** Java：fun.fengwk.kkstudio.platform.harness.local.LocalInteractionController.AnswerRequest */
export interface LocalInteractionControllerAnswerRequest {
  requestId: string
  questionId: string
  answer: unknown
}

/** Java：fun.fengwk.kkstudio.platform.harness.local.LocalInteractionController.DecisionRequest */
export interface LocalInteractionControllerDecisionRequest {
  decisionId: string
  decision: HarnessToolApprovalDecision
  reason?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.LocalRuntimeInventoryDTO */
export interface LocalRuntimeInventoryDTO {
  status: LocalRuntimeInventoryStatus
  partial: boolean
  items: LocalRuntimeInventoryItem[]
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.LocalRuntimeInventoryDTO.Item */
export interface LocalRuntimeInventoryItem {
  name: string
  description?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.LocalRuntimeInventoryRequestDTO */
export interface LocalRuntimeInventoryRequestDTO {
  cwd: string
  kind: string
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.LocalRuntimeInventoryDTO.Status */
export type LocalRuntimeInventoryStatus =
  | 'ok'
  | 'unsupported'
  | 'unavailable'

export const LOCAL_RUNTIME_INVENTORY_STATUS_VALUES: readonly LocalRuntimeInventoryStatus[] = [
  'ok',
  'unsupported',
  'unavailable',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentContentDTO */
export interface LocalSubagentContentDTO {
  subagent: LocalSubagentDTO
  revision: string
  items: LocalSubagentItemDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentDTO */
export interface LocalSubagentDTO {
  runId: string
  subagentId: string
  parentId?: string | null
  toolCallId?: string | null
  title?: string | null
  status: LocalSubagentStatus
  incomplete: boolean
  createdAt: number
  endedAt?: number | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentItemDTO */
export interface LocalSubagentItemDTO {
  index: number
  kind: LocalSubagentItemKind
  text?: string | null
  tool?: LocalSubagentToolDTO | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentItemDTO.Kind */
export type LocalSubagentItemKind =
  | 'TEXT'
  | 'THINKING'
  | 'TOOL'

export const LOCAL_SUBAGENT_ITEM_KIND_VALUES: readonly LocalSubagentItemKind[] = [
  'TEXT',
  'THINKING',
  'TOOL',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentDTO.Status */
export type LocalSubagentStatus =
  | 'RUNNING'
  | 'COMPLETED'
  | 'FAILED'
  | 'CANCELLED'
  | 'UNKNOWN'

export const LOCAL_SUBAGENT_STATUS_VALUES: readonly LocalSubagentStatus[] = [
  'RUNNING',
  'COMPLETED',
  'FAILED',
  'CANCELLED',
  'UNKNOWN',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentToolDTO.Action */
export interface LocalSubagentToolAction {
  kind: string
  target?: string | null
  paths?: string[] | null
  command?: string | null
  description?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentToolDTO */
export interface LocalSubagentToolDTO {
  callId: string
  tool: string
  state: string
  action: LocalSubagentToolAction
  input?: string | null
  inputTruncated?: boolean | null
  result?: string | null
  output?: LocalSubagentToolOutput | null
  exitCode?: number | null
  fileChanges?: LocalSubagentToolFileChange[] | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentToolDTO.FileChange */
export interface LocalSubagentToolFileChange {
  path: string
  status: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentToolDTO.Output */
export interface LocalSubagentToolOutput {
  text: string
  images: number
  truncated: boolean
  bytes: string
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.McpSecretUpdateDTO */
export interface McpSecretUpdateDTO {
  env?: Record<string, SecretUpdate> | null
  headers?: Record<string, SecretUpdate> | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.McpServerConfigDTO */
export interface McpServerConfigDTO {
  enabled: boolean
  description?: string | null
  timeoutSeconds?: number | null
  cwd?: string | null
  includeTools: string[]
  excludeTools: string[]
  type: string
  command?: string | null
  args?: string[] | null
  url?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.McpServerCreateDTO */
export interface McpServerCreateDTO {
  name: string
  config: McpServerConfigDTO
  secretPatch?: McpSecretUpdateDTO | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.McpServerDTO */
export interface McpServerDTO {
  id: string
  name: string
  config: McpServerConfigDTO
  secretConfigured: Record<string, boolean>
  version: string
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.McpServerUpdateDTO */
export interface McpServerUpdateDTO {
  expectedVersion: string
  name: string
  config: McpServerConfigDTO
  secretPatch?: McpSecretUpdateDTO | null
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelAbilitiesDTO */
export interface ModelAbilitiesDTO {
  tools: boolean
  reasoning: boolean
  midConversationSystemMessages: boolean
  messageLevelEffort: boolean
  inputModalities: ModelInputModality[]
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelCapabilitiesDTO */
export interface ModelCapabilitiesDTO {
  promptCacheOptions: PromptCacheOptionDTO[]
  defaultPromptCacheRetention?: PromptCacheRetention | null
  promptCacheState: PromptCacheState
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelCatalogAbilitiesDTO */
export interface ModelCatalogAbilitiesDTO {
  tools?: boolean | null
  reasoning?: boolean | null
  inputModalities?: ModelInputModality[] | null
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelCatalogCandidateDTO */
export interface ModelCatalogCandidateDTO {
  id: string
  provider: string
  modelId: string
  name: string
  limit?: ModelCatalogLimitDTO | null
  abilities: ModelCatalogAbilitiesDTO
  pricing?: ModelPricingDTO | null
  supportIssues: string[]
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelCatalogLimitDTO */
export interface ModelCatalogLimitDTO {
  context?: number | null
  input?: number | null
  output?: number | null
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelCatalogPageDTO */
export interface ModelCatalogPageDTO {
  generation: string
  loading: boolean
  error?: string | null
  items: ModelCatalogCandidateDTO[]
  nextCursor?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO */
export interface ModelConfigDTO {
  limit: ModelLimitDTO
  abilities: ModelAbilitiesDTO
  pricing: ModelPricingDTO | null
  defaultVariant?: string | null
  variants: ModelVariantDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO */
export interface SingleModelCreateDTO {
  type: 'MODEL'
  name: string
  description?: string | null
  providerName: string
  modelId: string
  config: ModelConfigDTO
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO */
export interface ModelGroupCreateDTO {
  type: 'GROUP'
  name: string
  description?: string | null
  group: ModelGroupConfigDTO
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelCreateDTO */
export type ModelCreateDTO =
  | SingleModelCreateDTO
  | ModelGroupCreateDTO

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.SingleModelDTO */
export interface SingleModelDTO {
  type: 'MODEL'
  id: string
  name: string
  description?: string | null
  providerName: string
  modelId: string
  config: ModelConfigDTO
  version: string
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupDTO */
export interface ModelGroupDTO {
  type: 'GROUP'
  id: string
  name: string
  description?: string | null
  group: ModelGroupConfigDTO
  config: ModelConfigDTO
  version: string
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO */
export type ModelDTO =
  | SingleModelDTO
  | ModelGroupDTO

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO */
export interface ModelGroupConfigDTO {
  members: ModelGroupMemberDTO[]
  fallbackStatusCodes: number[]
  cooldownSeconds: number
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO */
export interface ModelGroupMemberDTO {
  modelName: string
  variant: string
}

/** Java：fun.fengwk.kkstudio.harness.model.ModelInputModality */
export type ModelInputModality =
  | 'TEXT'
  | 'IMAGE'
  | 'AUDIO'
  | 'VIDEO'
  | 'DOCUMENT'

export const MODEL_INPUT_MODALITY_VALUES: readonly ModelInputModality[] = [
  'TEXT',
  'IMAGE',
  'AUDIO',
  'VIDEO',
  'DOCUMENT',
]

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelLimitDTO */
export interface ModelLimitDTO {
  context: number
  input?: number | null
  output: number
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingChangeDTO */
export interface ModelPricingChangeDTO {
  from: string
  base: ModelRateSetDTO
  rules: ModelPricingRuleDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingDTO */
export interface ModelPricingDTO {
  base: ModelRateSetDTO
  rules: ModelPricingRuleDTO[]
  changes: ModelPricingChangeDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingPreviewDTO */
export interface ModelPricingPreviewDTO {
  rates: ModelRateSetDTO | null
  activeFrom: string | null
  matchedRules: ModelPricingRuleDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingPreviewRequestDTO */
export interface ModelPricingPreviewRequestDTO {
  pricing?: ModelPricingDTO | null
  inputTokens: number
  requestedAt?: number | null
  serviceTier?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingRuleDTO */
export interface ModelPricingRuleDTO {
  type: string
  minInputTokens?: number | null
  maxInputTokensExclusive?: number | null
  input?: string | null
  output?: string | null
  cacheRead?: string | null
  cacheWrite?: string | null
  start?: string | null
  end?: string | null
  timezone?: string | null
  weekdays?: number[] | null
  serviceTier?: string | null
  factor?: string | null
  inputFactor?: string | null
  outputFactor?: string | null
  cacheReadFactor?: string | null
  cacheWriteFactor?: string | null
  reasoningFactor?: string | null
  cacheWriteByTtl?: Record<string, string> | null
  reasoning?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelRateSetDTO */
export interface ModelRateSetDTO {
  input: string
  output: string
  cacheRead: string
  cacheWrite: string | null
  cacheWriteByTtl: Record<string, string>
  reasoning?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.SingleModelUpdateDTO */
export interface SingleModelUpdateDTO {
  type: 'MODEL'
  name: string
  description?: string | null
  providerName: string
  modelId: string
  config: ModelConfigDTO
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupUpdateDTO */
export interface ModelGroupUpdateDTO {
  type: 'GROUP'
  name: string
  description?: string | null
  group: ModelGroupConfigDTO
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelUpdateDTO */
export type ModelUpdateDTO =
  | SingleModelUpdateDTO
  | ModelGroupUpdateDTO

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelVariantDTO */
export interface ModelVariantDTO {
  id: string
  promptCacheRetention: PromptCacheRetention
  reasoningEffort?: string | null
  protocolOptionsJson?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthCompleteRequestDTO */
export interface PluginAuthCompleteRequestDTO {
  authAttemptId: string
  callbackUrl: string
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthKindDTO.Interactive */
export interface PluginAuthKindInteractive {
  type: 'INTERACTIVE'
  regionCandidates: string[]
  automaticCallback: boolean
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthKindDTO.StaticKey */
export interface PluginAuthKindStaticKey {
  type: 'STATIC_KEY'
  secretField: string
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthKindDTO */
export type PluginAuthKindDTO =
  | PluginAuthKindInteractive
  | PluginAuthKindStaticKey

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthPrepareDTO */
export interface PluginAuthPrepareDTO {
  authAttemptId: string
  loginUrl: string
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthPrepareRequestDTO */
export interface PluginAuthPrepareRequestDTO {
  region?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthStatus */
export type PluginAuthStatus =
  | 'PENDING'
  | 'PROCESSING'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'UNCERTAIN'
  | 'INACTIVE'

export const PLUGIN_AUTH_STATUS_VALUES: readonly PluginAuthStatus[] = [
  'PENDING',
  'PROCESSING',
  'SUCCEEDED',
  'FAILED',
  'UNCERTAIN',
  'INACTIVE',
]

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthStatusDTO */
export interface PluginAuthStatusDTO {
  status: PluginAuthStatus
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthStatusRequestDTO */
export interface PluginAuthStatusRequestDTO {
  authAttemptId: string
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConfigurationDTO */
export interface PluginConfigurationDTO {
  version: string
  valuesJson: string
  valuesSchema: unknown
  defaults: unknown
  secrets: Record<string, PluginSecretProjectionDTO>
  credentialContextFields: string[]
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConfigurationUpdateRequestDTO */
export interface PluginConfigurationUpdateRequestDTO {
  expectedVersion: string
  valuesJson: string
  secretPatch?: Record<string, SecretUpdate> | null
  confirmCredentialReset?: boolean | null
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO.Authentication */
export type PluginConnectionCheckAuthentication =
  | 'ACCEPTED'
  | 'REJECTED'
  | 'UNAVAILABLE'
  | 'NOT_CHECKED'

export const PLUGIN_CONNECTION_CHECK_AUTHENTICATION_VALUES: readonly PluginConnectionCheckAuthentication[] = [
  'ACCEPTED',
  'REJECTED',
  'UNAVAILABLE',
  'NOT_CHECKED',
]

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO */
export interface PluginConnectionCheckDTO {
  pluginId: string
  appliedVersion: string
  checkedAt: number
  reachability: PluginConnectionCheckReachability
  authentication: PluginConnectionCheckAuthentication
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO.Reachability */
export type PluginConnectionCheckReachability =
  | 'REACHABLE'
  | 'UNREACHABLE'
  | 'NOT_CHECKED'
  | 'INDETERMINATE'

export const PLUGIN_CONNECTION_CHECK_REACHABILITY_VALUES: readonly PluginConnectionCheckReachability[] = [
  'REACHABLE',
  'UNREACHABLE',
  'NOT_CHECKED',
  'INDETERMINATE',
]

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckRequestDTO */
export interface PluginConnectionCheckRequestDTO {
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus */
export type PluginCredentialStatus =
  | 'NOT_CONNECTED'
  | 'CONNECTED'
  | 'REFRESH_FAILED'
  | 'REFRESH_UNCERTAIN'
  | 'REAUTH_REQUIRED'

export const PLUGIN_CREDENTIAL_STATUS_VALUES: readonly PluginCredentialStatus[] = [
  'NOT_CONNECTED',
  'CONNECTED',
  'REFRESH_FAILED',
  'REFRESH_UNCERTAIN',
  'REAUTH_REQUIRED',
]

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginDTO */
export interface PluginDTO {
  pluginId: string
  name: string
  pluginVersion: string
  authKind?: PluginAuthKindDTO | null
  status?: PluginCredentialStatus | null
  region?: string | null
  expiresAt?: number | null
  nextRefreshAt?: number | null
  lastRefreshedAt?: number | null
  lastRefreshError?: string | null
  configuration: PluginConfigurationDTO
  appliedVersion?: string | null
  connectionCheckSupported: boolean
  pluginToolNames: string[]
  applicationError?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginSecretProjectionDTO */
export interface PluginSecretProjectionDTO {
  description: string
  configured: boolean
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.PromptCacheOptionDTO */
export interface PromptCacheOptionDTO {
  retention: PromptCacheRetention
  ttlSeconds?: string | null
  writeMultiplier?: number | null
}

/** Java：fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention */
export type PromptCacheRetention =
  | 'NONE'
  | 'SHORT'
  | 'LONG'

export const PROMPT_CACHE_RETENTION_VALUES: readonly PromptCacheRetention[] = [
  'NONE',
  'SHORT',
  'LONG',
]

/** Java：fun.fengwk.kkstudio.harness.model.cache.PromptCacheState */
export type PromptCacheState =
  | 'CONFIGURABLE'
  | 'PROVIDER_MANAGED'
  | 'UNMANAGED'

export const PROMPT_CACHE_STATE_VALUES: readonly PromptCacheState[] = [
  'CONFIGURABLE',
  'PROVIDER_MANAGED',
  'UNMANAGED',
]

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO */
export interface ProviderCreateDTO {
  name: string
  providerType: ProviderType
  description?: string | null
  baseUrl?: string | null
  credential?: SecretUpdate | null
  modelCallTimeoutMillis?: string | null
  modelCallIdleTimeoutMillis?: string | null
  modelHttpRetryStatusCodes?: number[] | null
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO */
export interface ProviderDTO {
  id: string
  name: string
  description?: string | null
  providerType: ProviderType
  baseUrl?: string | null
  credential: SecretConfiguredDTO
  modelCallTimeoutMillis: string
  modelCallIdleTimeoutMillis: string
  modelHttpRetryStatusCodes: number[] | null
  version: string
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.harness.model.provider.ProviderType */
export type ProviderType =
  | 'openai'
  | 'openai_responses'
  | 'anthropic'
  | 'google'

export const PROVIDER_TYPE_VALUES: readonly ProviderType[] = [
  'openai',
  'openai_responses',
  'anthropic',
  'google',
]

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ProviderUpdateDTO */
export interface ProviderUpdateDTO {
  description?: string | null
  baseUrl?: string | null
  credential: SecretUpdate
  modelCallTimeoutMillis: string
  modelCallIdleTimeoutMillis: string
  modelHttpRetryStatusCodes?: number[] | null
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.studio.dto.ScheduleTriggerDTO */
export interface ScheduleTriggerDTO {
  type: ScheduleTriggerType
  frequency?: ScheduleTriggerFrequency | null
  localDate?: string | null
  time?: string | null
  weekday?: string | null
  minute?: number | null
  cron?: string | null
  catchUpMinutes?: number | null
}

/** Java：fun.fengwk.kkstudio.studio.schedule.ScheduleTriggerFrequency */
export type ScheduleTriggerFrequency =
  | 'DAILY'
  | 'WEEKDAYS'
  | 'WEEKLY'
  | 'HOURLY'
  | 'CRON'

export const SCHEDULE_TRIGGER_FREQUENCY_VALUES: readonly ScheduleTriggerFrequency[] = [
  'DAILY',
  'WEEKDAYS',
  'WEEKLY',
  'HOURLY',
  'CRON',
]

/** Java：fun.fengwk.kkstudio.studio.schedule.ScheduleTriggerType */
export type ScheduleTriggerType =
  | 'REPEAT'
  | 'ONCE'

export const SCHEDULE_TRIGGER_TYPE_VALUES: readonly ScheduleTriggerType[] = [
  'REPEAT',
  'ONCE',
]

/** Java：fun.fengwk.kkstudio.platform.secret.SecretConfiguredDTO */
export interface SecretConfiguredDTO {
  configured: boolean
}

/** Java：fun.fengwk.kkstudio.platform.secret.SecretUpdate */
export interface SecretUpdate {
  operation: SecretUpdateOperation
  value?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.secret.SecretUpdate.Operation */
export type SecretUpdateOperation =
  | 'KEEP'
  | 'SET'
  | 'CLEAR'

export const SECRET_UPDATE_OPERATION_VALUES: readonly SecretUpdateOperation[] = [
  'KEEP',
  'SET',
  'CLEAR',
]

/** Java：fun.fengwk.kkstudio.platform.account.dto.ShareRecipientDTO */
export interface ShareRecipientDTO {
  userId: string
  username: string
  disabled: boolean
}

/** Java：fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageDTO */
export interface SkillPackageDTO {
  id: string
  name: string
  description: string
  repository: string
  branch: string
  commitId: string
  accessToken: SecretConfiguredDTO
  includePatterns: string[]
  envKeys: string[]
  version: string
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackagePreviewDTO */
export interface SkillPackagePreviewDTO {
  repository: string
  branch: string
  commitId: string
  version?: string | null
  includePatterns: string[]
  skills: SkillPreviewDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackagePreviewRequestDTO */
export interface SkillPackagePreviewRequestDTO {
  packageId?: string | null
  repository?: string | null
  branch?: string | null
  accessToken?: SecretUpdate | null
  includePatterns?: string[] | null
}

/** Java：fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageSaveRequestDTO */
export interface SkillPackageSaveRequestDTO {
  packageId?: string | null
  repository?: string | null
  branch?: string | null
  accessToken?: SecretUpdate | null
  includePatterns?: string[] | null
  name: string
  description?: string | null
  commitId: string
  expectedVersion?: string | null
  env?: Record<string, SecretUpdate> | null
}

/** Java：fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPreviewDTO */
export interface SkillPreviewDTO {
  path: string
  name: string
  description: string
  selected: boolean
}

/** Java：fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO */
export interface StoragePresignedUrlDTO {
  method: StorageUrlMethod
  url: string
  headers: Record<string, string>
  expiresAt: number
  mediaType: string | null
  sizeBytes: string | null
}

/** Java：fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO */
export interface StorageUploadPendingDTO {
  type: 'PENDING'
  id: string
  presignedPut: StoragePresignedUrlDTO
  expiresAt: number
  originalWidth: number | null
  originalHeight: number | null
  storedWidth: number | null
  storedHeight: number | null
}

/** Java：fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO */
export interface StorageUploadReadyDTO {
  type: 'READY'
  id: string
  blobId: string
  expiresAt: number
  originalWidth: number | null
  originalHeight: number | null
  storedWidth: number | null
  storedHeight: number | null
}

/** Java：fun.fengwk.kkstudio.platform.storage.dto.StorageUploadDTO */
export type StorageUploadDTO =
  | StorageUploadPendingDTO
  | StorageUploadReadyDTO

/** Java：fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO */
export interface StorageUploadReserveRequestDTO {
  filename: string
  mediaType: string
  sizeBytes: string
  sha256: string
  reuseUploadId?: string | null
  originalWidth?: number | null
  originalHeight?: number | null
  storedWidth?: number | null
  storedHeight?: number | null
}

/** Java：fun.fengwk.kkstudio.platform.storage.dto.StorageUrlMethod */
export type StorageUrlMethod =
  | 'PUT'
  | 'GET'

export const STORAGE_URL_METHOD_VALUES: readonly StorageUrlMethod[] = [
  'PUT',
  'GET',
]

/** Java：fun.fengwk.kkstudio.platform.account.dto.StudioAccountDTO */
export interface StudioAccountDTO {
  id: string
  username: string
  role: StudioRole
}

/** Java：fun.fengwk.kkstudio.web.StudioDeploymentController.StudioDeploymentDTO */
export interface StudioDeploymentControllerStudioDeploymentDTO {
  deploymentId: string
}

/** Java：fun.fengwk.kkstudio.platform.account.dto.StudioLoginRequestDTO */
export interface StudioLoginRequestDTO {
  username?: string | null
  password?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.account.dto.StudioPasswordRequestDTO */
export interface StudioPasswordRequestDTO {
  currentPassword: string
  newPassword: string
}

/** Java：fun.fengwk.kkstudio.platform.account.role.StudioRole */
export type StudioRole =
  | 'ADMIN'
  | 'USER'

export const STUDIO_ROLE_VALUES: readonly StudioRole[] = [
  'ADMIN',
  'USER',
]

/** Java：fun.fengwk.kkstudio.platform.account.dto.StudioUserDTO */
export interface StudioUserDTO {
  id: string
  username: string
  role: StudioRole
  enabled: boolean
  createdAt: number
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsAdvancedDTO */
export interface SystemSettingsAdvancedDTO {
  processorLeaseDurationMillis: string
  processorHeartbeatIntervalMillis: string
  threadResolveFailureDelayMillis: string
  modelDispatchBusyFallbackDelayMillis: string
  toolPreflightFailureDelayMillis: string
  toolDispatchBusyFallbackDelayMillis: string
  applicationEventQueueCapacity: number
  applicationEventMaxBytes: string
  applicationEventSendTimeoutMillis: string
  applicationEventHeartbeatIntervalMillis: string
  postgresqlWorkNotificationPollMillis: string
  postgresqlWorkReconnectBackoffMillis: string
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsAiRuntimeDTO */
export interface SystemSettingsAiRuntimeDTO {
  retryMaxRetries: number
  retryBackoffStrategy: InvocationRetryBackoffStrategy
  retryBaseDelayMillis: string
  retryMaxDelayMillis: string
  compactionKeepRecentTokens: number
  subagentMaxDepth: number
  subagentMaxConcurrency: number
  subagentMaxTotalConcurrency: number
  jobWaitReminderMinutes: number
  modelHttpRetryStatusCodes: number[]
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsBackendNetworkDTO */
export interface SystemSettingsBackendNetworkDTO {
  proxyUrl?: string | null
  noProxyHosts: string
  allowedPrivateDestinations: string
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsDTO */
export interface SystemSettingsDTO {
  tool: SystemSettingsToolDTO
  aiRuntime: SystemSettingsAiRuntimeDTO
  environment: SystemSettingsEnvironmentDTO
  backendNetwork: SystemSettingsBackendNetworkDTO
  storageMedia: SystemSettingsStorageMediaDTO
  mux: SystemSettingsMuxDTO
  advanced: SystemSettingsAdvancedDTO
  version: string
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsEnvironmentDTO */
export interface SystemSettingsEnvironmentDTO {
  heartbeatTimeoutMillis: string
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsMuxDTO */
export interface SystemSettingsMuxDTO {
  stunUrls: string[]
  daemonUdpPort: number
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSchemaDTO */
export interface SystemSettingsSchemaDTO {
  sections: SystemSettingsSchemaSectionDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSchemaDTO.FieldDTO */
export interface SystemSettingsSchemaFieldDTO {
  path: string
  labelKey: string
  hintKey: string | null
  type: SystemSettingsSchemaFieldType
  nullable: boolean
  min: number | null
  max: number | null
  options: SystemSettingsSchemaOptionDTO[] | null
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSchemaDTO.FieldType */
export type SystemSettingsSchemaFieldType =
  | 'INTEGER'
  | 'INTEGER_LIST'
  | 'LONG'
  | 'TEXT'
  | 'TEXT_LIST'
  | 'ENUM'
  | 'PERMISSION'

export const SYSTEM_SETTINGS_SCHEMA_FIELD_TYPE_VALUES: readonly SystemSettingsSchemaFieldType[] = [
  'INTEGER',
  'INTEGER_LIST',
  'LONG',
  'TEXT',
  'TEXT_LIST',
  'ENUM',
  'PERMISSION',
]

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSchemaDTO.GroupDTO */
export interface SystemSettingsSchemaGroupDTO {
  key: string
  labelKey: string
  descriptionKey: string
  fields: SystemSettingsSchemaFieldDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSchemaDTO.OptionDTO */
export interface SystemSettingsSchemaOptionDTO {
  value: string
  labelKey: string
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSchemaDTO.SectionDTO */
export interface SystemSettingsSchemaSectionDTO {
  key: string
  labelKey: string
  descriptionKey: string
  groups: SystemSettingsSchemaGroupDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsStorageMediaDTO */
export interface SystemSettingsStorageMediaDTO {
  uploadExpiresSeconds: string
  s3PresignDefaultExpiresSeconds: string
  s3PresignMaxExpiresSeconds: string
  mediaProcessTimeoutMillis: string
  thumbnailMaxDimension: number
  thumbnailQuality: number
  imageTier: string
  maxImagesPerRequest: number
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsToolDTO */
export interface SystemSettingsToolDTO {
  permission: Record<string, SystemSettingsToolPermissionRuleDTO[]>
  maxOutputMib: number
  modelGatewayBusyRetryMillis: string
  toolGatewayOverloadRetryMillis: string
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsToolDTO.PermissionRuleDTO */
export interface SystemSettingsToolPermissionRuleDTO {
  pattern: string
  action: string
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO */
export interface SystemSettingsUpdateDTO {
  tool: SystemSettingsToolDTO
  aiRuntime: SystemSettingsAiRuntimeDTO
  environment: SystemSettingsEnvironmentDTO
  backendNetwork: SystemSettingsBackendNetworkDTO
  storageMedia: SystemSettingsStorageMediaDTO
  mux: SystemSettingsMuxDTO
  advanced: SystemSettingsAdvancedDTO
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.studio.workbench.TabDTO */
export interface TabDTO {
  id: string
  title: string | null
  position: number
  layout: unknown
  version: string
}

/** Java：fun.fengwk.kkstudio.web.daemon.TempAttachmentArchiveController.ArchiveStatus */
export interface TempAttachmentArchiveControllerArchiveStatus {
  archived: boolean
}

/** Java：fun.fengwk.kkstudio.harness.api.command.ThreadCommandState */
export type ThreadCommandState =
  | 'QUEUED'
  | 'APPLIED'
  | 'CANCELLED'

export const THREAD_COMMAND_STATE_VALUES: readonly ThreadCommandState[] = [
  'QUEUED',
  'APPLIED',
  'CANCELLED',
]

/** Java：fun.fengwk.kkstudio.harness.api.command.ThreadCommandType */
export type ThreadCommandType =
  | 'USER_MESSAGE'
  | 'CUSTOM_MESSAGE'
  | 'NOTIFICATION'

export const THREAD_COMMAND_TYPE_VALUES: readonly ThreadCommandType[] = [
  'USER_MESSAGE',
  'CUSTOM_MESSAGE',
  'NOTIFICATION',
]

/** Java：fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl */
export type ThreadExecutionControl =
  | 'RUNNABLE'
  | 'STOPPED'

export const THREAD_EXECUTION_CONTROL_VALUES: readonly ThreadExecutionControl[] = [
  'RUNNABLE',
  'STOPPED',
]

/** Java：fun.fengwk.kkstudio.harness.api.thread.ThreadKind */
export type ThreadKind =
  | 'USER'
  | 'SUBAGENT'
  | 'COMPACTION'

export const THREAD_KIND_VALUES: readonly ThreadKind[] = [
  'USER',
  'SUBAGENT',
  'COMPACTION',
]

/** Java：fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus */
export type ThreadRuntimeStatus =
  | 'RUNNING'
  | 'EXIT_PENDING'
  | 'WAITING'
  | 'IDLE'

export const THREAD_RUNTIME_STATUS_VALUES: readonly ThreadRuntimeStatus[] = [
  'RUNNING',
  'EXIT_PENDING',
  'WAITING',
  'IDLE',
]

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ToolCatalogEntryDTO */
export interface ToolCatalogEntryDTO {
  name: string
  description: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.ToolInvocationDTO */
export interface ToolInvocationDTO {
  id: string
  threadId: string
  turnStartEntryId: string
  assistantEntryId: string
  callIndex: number
  status: ToolInvocationStatus
  attempt: number
  toolCallId: string
  queuedBehindToolCallId: string | null
  toolName: string
  rendererKey: string
  environmentId: string | null
  requiredEnvironmentId: string | null
  requiredEnvironmentName: string | null
  environmentWaitFreshnessAt: number | null
  waitingForEnvironment: boolean
  argumentsJson: string
  approval: unknown | null
  result: unknown | null
  error: unknown | null
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus */
export type ToolInvocationStatus =
  | 'WAITING_APPROVAL'
  | 'WAITING_INPUT'
  | 'READY'
  | 'RUNNING'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'
  | 'UNKNOWN'

export const TOOL_INVOCATION_STATUS_VALUES: readonly ToolInvocationStatus[] = [
  'WAITING_APPROVAL',
  'WAITING_INPUT',
  'READY',
  'RUNNING',
  'SUCCEEDED',
  'FAILED',
  'CANCELLED',
  'UNKNOWN',
]

/** Java：fun.fengwk.kkstudio.harness.api.history.ToolResultStatus */
export type ToolResultStatus =
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'
  | 'UNKNOWN'

export const TOOL_RESULT_STATUS_VALUES: readonly ToolResultStatus[] = [
  'SUCCEEDED',
  'FAILED',
  'CANCELLED',
  'UNKNOWN',
]

/** Java：fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome */
export type TurnEndOutcome =
  | 'COMPLETED'
  | 'FAILED'
  | 'STOPPED'
  | 'CANCELLED'

export const TURN_END_OUTCOME_VALUES: readonly TurnEndOutcome[] = [
  'COMPLETED',
  'FAILED',
  'STOPPED',
  'CANCELLED',
]

/** Java：fun.fengwk.kkstudio.platform.account.dto.UpdateStudioUserRequestDTO */
export interface UpdateStudioUserRequestDTO {
  username?: string | null
  role?: StudioRole | null
  password?: string | null
  enabled?: boolean | null
}

/** Java：fun.fengwk.kkstudio.studio.workbench.WorkbenchThreads.Location */
export interface WorkbenchThreadsLocation {
  spaceId: string
  sessionId: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode */
export type WorkspaceMode =
  | 'MANAGED'
  | 'EXISTING'

export const WORKSPACE_MODE_VALUES: readonly WorkspaceMode[] = [
  'MANAGED',
  'EXISTING',
]

export interface ApiRoutes {
  'DELETE /api/chat-spaces/{spaceId}': {
    path: { spaceId: string }
    body: ChatSpaceDeleteDTO
    response: void
    responseType: 'void'
  }
  'DELETE /api/chat-spaces/{spaceId}/groups/{groupId}': {
    path: { groupId: string; spaceId: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/chat-spaces/{spaceId}/members/{userId}': {
    path: { spaceId: string; userId: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/chat-spaces/{spaceId}/membership': {
    path: { spaceId: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/chat-spaces/{spaceId}/threads/{threadId}': {
    path: { spaceId: string; threadId: string }
    body: BranchDeleteDTO
    response: void
    responseType: 'void'
  }
  'DELETE /api/me/plugins/{pluginId}/auth': {
    path: { pluginId: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/platform/agents/{id}': {
    path: { id: string }
    query: { expectedVersion: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/platform/agents/{id}/shares/me': {
    path: { id: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/platform/agents/{id}/shares/{userId}': {
    path: { id: string; userId: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/platform/environments/{environmentId}': {
    path: { environmentId: string }
    query: { expectedVersion: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/platform/environments/{id}/shares/me': {
    path: { id: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/platform/environments/{id}/shares/{userId}': {
    path: { id: string; userId: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/platform/mcp-servers/{mcpServerId}': {
    path: { mcpServerId: string }
    query: { expectedVersion: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/platform/models/{*name}': {
    path: { name: string }
    query: { expectedVersion: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/platform/providers/{name}': {
    path: { name: string }
    query: { expectedVersion: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/platform/skill-packages/{id}': {
    path: { id: string }
    query: { expectedVersion: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/platform/storage/uploads/{uploadId}': {
    path: { uploadId: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/schedules/{id}': {
    path: { id: string }
    query: { expectedVersion: string }
    response: void
    responseType: 'void'
  }
  'DELETE /api/workbench/tabs/{id}': {
    path: { id: string }
    query: { expectedVersion: string }
    response: void
    responseType: 'void'
  }
  'GET /api/auth/deployment': {
    response: StudioDeploymentControllerStudioDeploymentDTO
  }
  'GET /api/auth/me': {
    response: StudioAccountDTO
  }
  'GET /api/chat-spaces': {
    response: ChatSpaceDTO[]
  }
  'GET /api/chat-spaces/{spaceId}/agents': {
    path: { spaceId: string }
    response: ChatSpaceAgentDTO[]
  }
  'GET /api/chat-spaces/{spaceId}/environments': {
    path: { spaceId: string }
    response: ChatSpaceEnvironmentDTO[]
  }
  'GET /api/chat-spaces/{spaceId}/environments/{environmentId}/workspace-capability': {
    path: { environmentId: string; spaceId: string }
    response: ChatSpaceWorkspaceCapabilityDTO
  }
  'GET /api/chat-spaces/{spaceId}/members': {
    path: { spaceId: string }
    response: ChatSpaceMemberDTO[]
  }
  'GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive': {
    path: { receiptId: string; sessionId: string; spaceId: string }
    response: TempAttachmentArchiveControllerArchiveStatus
  }
  'GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive/download': {
    path: { receiptId: string; sessionId: string; spaceId: string }
    response: Blob
    responseType: 'blob'
  }
  'GET /api/chat-spaces/{spaceId}/threads/{threadId}/workspace': {
    path: { spaceId: string; threadId: string }
    response: ChatSpaceThreadWorkspaceDTO
  }
  'GET /api/chat-spaces/{spaceId}/threads/{threadId}/workspace/checkpoints/{turnEndEntryId}': {
    path: { spaceId: string; threadId: string; turnEndEntryId: string }
    response: ChatSpaceWorkspaceCheckpointDTO
  }
  'GET /api/chat-spaces/{spaceId}/tree': {
    path: { spaceId: string }
    response: ChatSpaceTreeDTO
  }
  'GET /api/chat-spaces/{spaceId}/user-directory': {
    path: { spaceId: string }
    response: ChatSpaceDirectoryInputsUser[]
  }
  'GET /api/harness/actor-threads': {
    response: HarnessActorThreadDTO[]
  }
  'GET /api/harness/builtin/sessions/{sessionId}/entries/{entryId}/provider-request': {
    path: { entryId: string; sessionId: string }
    response: HarnessProviderRequestPreviewDTO
  }
  'GET /api/harness/builtin/threads/{threadId}/request-summary': {
    path: { threadId: string }
    response: HarnessRequestSummaryDTO
  }
  'GET /api/harness/files': {
    query: { download?: boolean; fileToken: string }
    response: Blob
    responseType: 'blob'
  }
  'GET /api/harness/interactions': {
    query: { cursor?: string; limit?: number; rootThreadId?: string }
    response: InteractionPageDTO
  }
  'GET /api/harness/sessions/{sessionId}/entries/{entryId}/system/{section}': {
    path: { entryId: string; section: string; sessionId: string }
    response: HarnessSystemSectionDTO
  }
  'GET /api/harness/threads/{threadId}': {
    path: { threadId: string }
    query: { afterEntryId?: string }
    response: HarnessThreadSnapshotDTO
  }
  'GET /api/harness/threads/{threadId}/compaction-availability': {
    path: { threadId: string }
    response: HarnessManualCompactionDTO
  }
  'GET /api/harness/threads/{threadId}/local-models': {
    path: { threadId: string }
    query: { agentId: string }
    response: HarnessLocalModelsDTO
  }
  'GET /api/harness/threads/{threadId}/local-subagents': {
    path: { threadId: string }
    response: LocalSubagentDTO[]
  }
  'GET /api/harness/threads/{threadId}/local-subagents/content': {
    path: { threadId: string }
    query: { afterRevision?: string; runId: string; subagentId: string }
    response: LocalSubagentContentDTO
  }
  'GET /api/harness/threads/{threadId}/tree': {
    path: { threadId: string }
    response: HarnessThreadTreeNodeDTO[]
  }
  'GET /api/me/cli-confirmations/{requestId}': {
    path: { requestId: string }
    response: CliConfirmationDTO
  }
  'GET /api/me/config-sync': {
    response: ConfigSyncInventoryDTO
  }
  'GET /api/me/plugins': {
    response: PluginDTO[]
  }
  'GET /api/me/plugins/{pluginId}': {
    path: { pluginId: string }
    response: PluginDTO
  }
  'GET /api/platform/agents': {
    response: AgentDTO[]
  }
  'GET /api/platform/agents/{id}/shares': {
    path: { id: string }
    response: ShareRecipientDTO[]
  }
  'GET /api/platform/agents/{id}/shares/me/cli-permissions': {
    path: { id: string }
    response: AgentShareCliDTO
  }
  'GET /api/platform/environments': {
    response: EnvironmentDTO[]
  }
  'GET /api/platform/environments/{environmentId}': {
    path: { environmentId: string }
    response: EnvironmentDTO
  }
  'GET /api/platform/environments/{environmentId}/events': {
    path: { environmentId: string }
    response: EnvironmentEventDTO[]
  }
  'GET /api/platform/environments/{environmentId}/install-script': {
    path: { environmentId: string }
    query: { os: DaemonOperatingSystem }
    response: string
    responseType: 'text'
  }
  'GET /api/platform/environments/{environmentId}/installed-skills': {
    path: { environmentId: string }
    response: InstalledSkillDTO[]
  }
  'GET /api/platform/environments/{environmentId}/local-runtimes': {
    path: { environmentId: string }
    response: EnvironmentLocalRuntimeDTO[]
  }
  'GET /api/platform/environments/{environmentId}/runtime': {
    path: { environmentId: string }
    response: EnvironmentRuntimeStatusDTO
  }
  'GET /api/platform/environments/{environmentId}/uninstall-script': {
    path: { environmentId: string }
    query: { deleteCardData?: boolean; os: DaemonOperatingSystem }
    response: string
    responseType: 'text'
  }
  'GET /api/platform/environments/{id}/shares': {
    path: { id: string }
    response: ShareRecipientDTO[]
  }
  'GET /api/platform/mcp-servers': {
    response: McpServerDTO[]
  }
  'GET /api/platform/mcp-servers/{mcpServerId}': {
    path: { mcpServerId: string }
    response: McpServerDTO
  }
  'GET /api/platform/model-catalog': {
    query: { cursor?: string; limit?: number; query?: string }
    response: ModelCatalogPageDTO
  }
  'GET /api/platform/models': {
    response: ModelDTO[]
  }
  'GET /api/platform/models/capabilities': {
    query: { modelId: string; providerName: string }
    response: ModelCapabilitiesDTO
  }
  'GET /api/platform/providers': {
    response: ProviderDTO[]
  }
  'GET /api/platform/providers/{name}/remote-models': {
    path: { name: string }
    response: string[]
  }
  'GET /api/platform/settings': {
    response: SystemSettingsDTO
  }
  'GET /api/platform/settings/image-input': {
    response: ImageInputSettingsDTO
  }
  'GET /api/platform/settings/schema': {
    response: SystemSettingsSchemaDTO
  }
  'GET /api/platform/skill-packages': {
    response: SkillPackageDTO[]
  }
  'GET /api/platform/skill-packages/{id}': {
    path: { id: string }
    response: SkillPackageDTO
  }
  'GET /api/platform/tools': {
    response: ToolCatalogEntryDTO[]
  }
  'GET /api/schedules': {
    response: ChatSpaceScheduleDTO[]
  }
  'GET /api/schedules/{id}/runs': {
    path: { id: string }
    query: { before?: string }
    response: ChatSpaceScheduleRunPageDTO
  }
  'GET /api/users': {
    response: StudioUserDTO[]
  }
  'GET /api/workbench/agents': {
    response: ChatSpaceAgentDTO[]
  }
  'GET /api/workbench/environments': {
    response: ChatSpaceEnvironmentDTO[]
  }
  'GET /api/workbench/tabs': {
    response: TabDTO[]
  }
  'GET /api/workbench/threads/{threadId}': {
    path: { threadId: string }
    response: WorkbenchThreadsLocation
  }
  'PATCH /api/chat-spaces/{spaceId}': {
    path: { spaceId: string }
    body: ChatSpacePatchDTO
    response: ChatSpaceDTO
  }
  'PATCH /api/chat-spaces/{spaceId}/groups/{groupId}': {
    path: { groupId: string; spaceId: string }
    body: ChatSpaceGroupPatchDTO
    response: void
    responseType: 'void'
  }
  'PATCH /api/chat-spaces/{spaceId}/sessions/{id}': {
    path: { id: string; spaceId: string }
    body: ChatSpaceSessionPatchDTO
    response: void
    responseType: 'void'
  }
  'PATCH /api/chat-spaces/{spaceId}/threads/{threadId}': {
    path: { spaceId: string; threadId: string }
    body: ChatSpaceThreadPatchDTO
    response: void
    responseType: 'void'
  }
  'PATCH /api/schedules/{id}': {
    path: { id: string }
    body: ChatSpaceSchedulePatchDTO
    response: ChatSpaceScheduleDTO
  }
  'PATCH /api/users/{id}': {
    path: { id: string }
    body: UpdateStudioUserRequestDTO
    response: StudioUserDTO
  }
  'PATCH /api/workbench/tabs/{id}': {
    path: { id: string }
    body: unknown
    response: TabDTO
  }
  'POST /api/auth/login': {
    body?: StudioLoginRequestDTO
    response: StudioAccountDTO
  }
  'POST /api/auth/logout': {
    response: void
    responseType: 'void'
  }
  'POST /api/chat-spaces': {
    body: ChatSpaceCreateDTO
    response: ChatSpaceDTO
  }
  'POST /api/chat-spaces/{spaceId}/environments/{environmentId}/directories': {
    path: { environmentId: string; spaceId: string }
    body: HostDirectoryQuery
    response: HostDirectoryPage
  }
  'POST /api/chat-spaces/{spaceId}/forks': {
    path: { spaceId: string }
    body: ChatSpaceForksRequest
    response: ChatSpaceForksCreated
  }
  'POST /api/chat-spaces/{spaceId}/groups': {
    path: { spaceId: string }
    body: ChatSpaceGroupCreateDTO
    response: ChatSpaceGroupCreatedDTO
  }
  'POST /api/chat-spaces/{spaceId}/sessions': {
    path: { spaceId: string }
    body: ChatSpaceSessionCreateDTO
    response: ChatSpaceSessionCreatedDTO
  }
  'POST /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive': {
    path: { receiptId: string; sessionId: string; spaceId: string }
    response: TempAttachmentArchiveControllerArchiveStatus
  }
  'POST /api/chat-spaces/{spaceId}/threads/{sourceId}/branches': {
    path: { sourceId: string; spaceId: string }
    body: ChatSpaceBranchCreateDTO
    response: HarnessTurnReceiptDTO
  }
  'POST /api/chat-spaces/{spaceId}/threads/{threadId}/workspace/rebuild': {
    path: { spaceId: string; threadId: string }
    body?: ChatSpaceWorkspaceRebuildDTO
    response: ChatSpaceThreadWorkspaceDTO
  }
  'POST /api/chat-spaces/{spaceId}/threads/{threadId}/workspace/rebuild-confirmation': {
    path: { spaceId: string; threadId: string }
    response: ChatSpaceWorkspaceRebuildPreviewDTO
  }
  'POST /api/daemon/bind': {
    response: EnvironmentBindResponseDTO
  }
  'POST /api/harness/builtin/threads/{threadId}/stream-catchup': {
    path: { threadId: string }
    body: HarnessThreadStreamCatchupDTO
    response: void
    responseType: 'void'
  }
  'POST /api/harness/files/download-url': {
    query: { fileToken: string }
    response: StoragePresignedUrlDTO
  }
  'POST /api/harness/files/preview-url': {
    query: { fileToken: string }
    response: StoragePresignedUrlDTO
  }
  'POST /api/harness/threads/{threadId}/compact': {
    path: { threadId: string }
    body: HarnessThreadCompactDTO
    response: HarnessThreadCompactResultDTO
  }
  'POST /api/harness/threads/{threadId}/executions/{executionId}/abandon': {
    path: { executionId: string; threadId: string }
    body: HarnessExecutionAbandonDTO
    response: HarnessThreadSnapshotDTO
  }
  'POST /api/harness/threads/{threadId}/jobs/cancel': {
    path: { threadId: string }
    body: HarnessJobCancelDTO
    response: void
    responseType: 'void'
  }
  'POST /api/harness/threads/{threadId}/local-turns/{runId}/question': {
    path: { runId: string; threadId: string }
    body: LocalInteractionControllerAnswerRequest
    response: LocalAnswerReceiptDTO
  }
  'POST /api/harness/threads/{threadId}/stop': {
    path: { threadId: string }
    body: HarnessThreadStopDTO
    response: HarnessThreadStopResultDTO
  }
  'POST /api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/input': {
    path: { threadId: string; toolInvocationId: string }
    body: HarnessToolInputDTO
    response: HarnessToolInputResultDTO
  }
  'POST /api/harness/threads/{threadId}/turns': {
    path: { threadId: string }
    body: HarnessTurnSubmissionDTO
    response: HarnessTurnReceiptDTO
  }
  'POST /api/ide/environments/{environmentId}/recovery': {
    path: { environmentId: string }
    body: IdeRecoveryRequestDTO
    response: IdeRecoveryResponseDTO
  }
  'POST /api/ide/environments/{environmentId}/views/{viewId}/apply-mobile-layout': {
    path: { environmentId: string; viewId: string }
    body: EnvironmentIdeViewBindingDTO
    response: void
    responseType: 'void'
  }
  'POST /api/ide/environments/{environmentId}/views/{viewId}/close': {
    path: { environmentId: string; viewId: string }
    body: EnvironmentIdeCloseViewDTO
    response: void
    responseType: 'void'
  }
  'POST /api/me/cli-confirmations/{requestId}': {
    path: { requestId: string }
    body: CliConfirmationRequest
    response: CliConfirmationApproved
  }
  'POST /api/me/config-sync/check-import': {
    body: ConfigSyncImportCheckRequestDTO
    response: ConfigSyncImportCheckDTO
  }
  'POST /api/me/config-sync/export': {
    body: ConfigSyncExportRequestDTO
    response: ConfigSyncExportDTO
  }
  'POST /api/me/config-sync/import': {
    body: ConfigSyncImportRequestDTO
    response: ConfigSyncImportResultDTO
  }
  'POST /api/me/plugins/{pluginId}/auth/complete': {
    path: { pluginId: string }
    body: PluginAuthCompleteRequestDTO
    response: PluginAuthStatusDTO
  }
  'POST /api/me/plugins/{pluginId}/auth/prepare': {
    path: { pluginId: string }
    body: PluginAuthPrepareRequestDTO
    response: PluginAuthPrepareDTO
  }
  'POST /api/me/plugins/{pluginId}/auth/status': {
    path: { pluginId: string }
    body: PluginAuthStatusRequestDTO
    response: PluginAuthStatusDTO
  }
  'POST /api/me/plugins/{pluginId}/check-connection': {
    path: { pluginId: string }
    body: PluginConnectionCheckRequestDTO
    response: PluginConnectionCheckDTO
  }
  'POST /api/platform/agents': {
    body: AgentCreateDTO
    response: AgentDTO
  }
  'POST /api/platform/config-sync/system-settings/export': {
    response: ConfigSyncExportDTO
  }
  'POST /api/platform/config-sync/system-settings/import': {
    body: ConfigSyncSystemSettingsImportRequestDTO
    response: ConfigSyncSystemSettingsImportResultDTO
  }
  'POST /api/platform/environments': {
    body: EnvironmentCreateDTO
    response: EnvironmentDTO
  }
  'POST /api/platform/environments/{environmentId}/bind-codes': {
    path: { environmentId: string }
    body: EnvironmentBindCodeRequestDTO
    response: EnvironmentBindCodeDTO
  }
  'POST /api/platform/environments/{environmentId}/local-runtimes/{runtime}/inventory': {
    path: { environmentId: string; runtime: string }
    body: LocalRuntimeInventoryRequestDTO
    response: LocalRuntimeInventoryDTO
  }
  'POST /api/platform/environments/{environmentId}/sync-skills': {
    path: { environmentId: string }
    response: InstalledSkillDTO[]
  }
  'POST /api/platform/environments/{environmentId}/update-daemon': {
    path: { environmentId: string }
    response: EnvironmentUpdateStartDTO
  }
  'POST /api/platform/mcp-servers': {
    body: McpServerCreateDTO
    response: McpServerDTO
  }
  'POST /api/platform/model-catalog/refresh': {
    response: ModelCatalogPageDTO
  }
  'POST /api/platform/models': {
    body: ModelCreateDTO
    response: ModelDTO
  }
  'POST /api/platform/models/pricing-preview': {
    body: ModelPricingPreviewRequestDTO
    response: ModelPricingPreviewDTO
  }
  'POST /api/platform/providers': {
    body: ProviderCreateDTO
    response: ProviderDTO
  }
  'POST /api/platform/skill-packages': {
    body: SkillPackageSaveRequestDTO
    response: SkillPackageDTO
  }
  'POST /api/platform/skill-packages/preview': {
    body: SkillPackagePreviewRequestDTO
    response: SkillPackagePreviewDTO
  }
  'POST /api/platform/storage/uploads': {
    body: StorageUploadReserveRequestDTO
    response: StorageUploadDTO
  }
  'POST /api/platform/storage/uploads/{uploadId}/complete': {
    path: { uploadId: string }
    response: StorageUploadDTO
  }
  'POST /api/schedules': {
    body: ChatSpaceScheduleDraftDTO
    response: ChatSpaceScheduleDTO
  }
  'POST /api/schedules/{id}/runs': {
    path: { id: string }
    response: ChatSpaceScheduleRunDTO
  }
  'POST /api/users': {
    body: CreateStudioUserRequestDTO
    response: StudioUserDTO
  }
  'POST /api/workbench/tabs': {
    body: unknown
    response: TabDTO
  }
  'PUT /api/auth/password': {
    body: StudioPasswordRequestDTO
    response: void
    responseType: 'void'
  }
  'PUT /api/chat-spaces/{spaceId}/groups/{groupId}/position': {
    path: { groupId: string; spaceId: string }
    body: ChatSpaceGroupPositionDTO
    response: void
    responseType: 'void'
  }
  'PUT /api/chat-spaces/{spaceId}/members/{userId}': {
    path: { spaceId: string; userId: string }
    response: void
    responseType: 'void'
  }
  'PUT /api/chat-spaces/{spaceId}/owner': {
    path: { spaceId: string }
    body: ChatSpaceTransferDTO
    response: ChatSpaceDTO
  }
  'PUT /api/chat-spaces/{spaceId}/sessions/{id}/position': {
    path: { id: string; spaceId: string }
    body: ChatSpaceSessionPositionDTO
    response: void
    responseType: 'void'
  }
  'PUT /api/harness/threads/{threadId}/local-turns/{runId}/approvals/{approvalId}': {
    path: { approvalId: string; runId: string; threadId: string }
    body: LocalInteractionControllerDecisionRequest
    response: void
    responseType: 'void'
  }
  'PUT /api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/approval': {
    path: { threadId: string; toolInvocationId: string }
    body: HarnessToolApprovalDTO
    response: ToolInvocationDTO
  }
  'PUT /api/harness/threads/{threadId}/yolo': {
    path: { threadId: string }
    body: HarnessThreadYoloUpdateDTO
    response: HarnessThreadDTO
  }
  'PUT /api/ide/environments/{environmentId}/views/{viewId}': {
    path: { environmentId: string; viewId: string }
    body: EnvironmentIdeOpenViewDTO
    response: EnvironmentIdeViewDTO
  }
  'PUT /api/ide/environments/{environmentId}/views/{viewId}/directory': {
    path: { environmentId: string; viewId: string }
    body: EnvironmentIdeChangeDirectoryDTO
    response: EnvironmentIdeViewDTO
  }
  'PUT /api/me/plugins/{pluginId}/configuration': {
    path: { pluginId: string }
    body: PluginConfigurationUpdateRequestDTO
    response: PluginDTO
  }
  'PUT /api/platform/agents/{id}': {
    path: { id: string }
    body: AgentUpdateDTO
    response: AgentDTO
  }
  'PUT /api/platform/agents/{id}/shares/me/cli-permissions': {
    path: { id: string }
    body: AgentShareCliDTO
    response: void
    responseType: 'void'
  }
  'PUT /api/platform/agents/{id}/shares/{userId}': {
    path: { id: string; userId: string }
    response: void
    responseType: 'void'
  }
  'PUT /api/platform/environments/{environmentId}': {
    path: { environmentId: string }
    body: EnvironmentUpdateDTO
    response: EnvironmentDTO
  }
  'PUT /api/platform/environments/{id}/shares/{userId}': {
    path: { id: string; userId: string }
    response: void
    responseType: 'void'
  }
  'PUT /api/platform/mcp-servers/{mcpServerId}': {
    path: { mcpServerId: string }
    body: McpServerUpdateDTO
    response: McpServerDTO
  }
  'PUT /api/platform/models/{*name}': {
    path: { name: string }
    body: ModelUpdateDTO
    response: ModelDTO
  }
  'PUT /api/platform/providers/{name}': {
    path: { name: string }
    body: ProviderUpdateDTO
    response: ProviderDTO
  }
  'PUT /api/platform/settings': {
    body: SystemSettingsUpdateDTO
    response: SystemSettingsDTO
  }
}

export const API_RESPONSE_TYPES: Partial<Record<keyof ApiRoutes, 'text' | 'blob' | 'void'>> = {
  'DELETE /api/chat-spaces/{spaceId}': 'void',
  'DELETE /api/chat-spaces/{spaceId}/groups/{groupId}': 'void',
  'DELETE /api/chat-spaces/{spaceId}/members/{userId}': 'void',
  'DELETE /api/chat-spaces/{spaceId}/membership': 'void',
  'DELETE /api/chat-spaces/{spaceId}/threads/{threadId}': 'void',
  'DELETE /api/me/plugins/{pluginId}/auth': 'void',
  'DELETE /api/platform/agents/{id}': 'void',
  'DELETE /api/platform/agents/{id}/shares/me': 'void',
  'DELETE /api/platform/agents/{id}/shares/{userId}': 'void',
  'DELETE /api/platform/environments/{environmentId}': 'void',
  'DELETE /api/platform/environments/{id}/shares/me': 'void',
  'DELETE /api/platform/environments/{id}/shares/{userId}': 'void',
  'DELETE /api/platform/mcp-servers/{mcpServerId}': 'void',
  'DELETE /api/platform/models/{*name}': 'void',
  'DELETE /api/platform/providers/{name}': 'void',
  'DELETE /api/platform/skill-packages/{id}': 'void',
  'DELETE /api/platform/storage/uploads/{uploadId}': 'void',
  'DELETE /api/schedules/{id}': 'void',
  'DELETE /api/workbench/tabs/{id}': 'void',
  'GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive/download': 'blob',
  'GET /api/harness/files': 'blob',
  'GET /api/platform/environments/{environmentId}/install-script': 'text',
  'GET /api/platform/environments/{environmentId}/uninstall-script': 'text',
  'PATCH /api/chat-spaces/{spaceId}/groups/{groupId}': 'void',
  'PATCH /api/chat-spaces/{spaceId}/sessions/{id}': 'void',
  'PATCH /api/chat-spaces/{spaceId}/threads/{threadId}': 'void',
  'POST /api/auth/logout': 'void',
  'POST /api/harness/builtin/threads/{threadId}/stream-catchup': 'void',
  'POST /api/harness/threads/{threadId}/jobs/cancel': 'void',
  'POST /api/ide/environments/{environmentId}/views/{viewId}/apply-mobile-layout': 'void',
  'POST /api/ide/environments/{environmentId}/views/{viewId}/close': 'void',
  'PUT /api/auth/password': 'void',
  'PUT /api/chat-spaces/{spaceId}/groups/{groupId}/position': 'void',
  'PUT /api/chat-spaces/{spaceId}/members/{userId}': 'void',
  'PUT /api/chat-spaces/{spaceId}/sessions/{id}/position': 'void',
  'PUT /api/harness/threads/{threadId}/local-turns/{runId}/approvals/{approvalId}': 'void',
  'PUT /api/platform/agents/{id}/shares/me/cli-permissions': 'void',
  'PUT /api/platform/agents/{id}/shares/{userId}': 'void',
  'PUT /api/platform/environments/{id}/shares/{userId}': 'void',
}
