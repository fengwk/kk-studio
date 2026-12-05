/**
 * 由 Web 控制器签名与生产 HTTP Jackson 3 mapper 生成的全部传输契约；请勿手改。
 *
 * 生成器：web 测试源码 TsContractGenerator
 * 重新生成：scripts/dev/verify/generated-contracts/write.sh
 * 漂移门禁：TsContractArtifactTest（mvn verify 覆盖）
 */

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO */
export interface AgentCreateDTO {
  description?: string | null
  driver: string
  systemPrompt?: string | null
  defaultModelId?: string | null
  variant?: string | null
  tools: string[]
  skills: string[]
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
  systemPrompt?: string | null
  defaultModelId?: string | null
  variant?: string | null
  tools: string[]
  skills: string[]
  subagentIds: string[]
  runtime?: string | null
  model?: string | null
  effort?: string | null
  nativeAgent?: string | null
  launchArgs: string[]
  archived: boolean
  sharedSpaceCount: number
  version: string
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.AgentRestoreRequestDTO */
export interface AgentRestoreRequestDTO {
  version: string
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.AgentSummaryDTO */
export interface AgentSummaryDTO {
  name: string
  description?: string | null
  driver?: string | null
  modelName?: string | null
  variant?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO */
export interface AgentUpdateDTO {
  description?: string | null
  driver: string
  systemPrompt?: string | null
  defaultModelId?: string | null
  variant?: string | null
  tools: string[]
  skills: string[]
  subagentIds: string[]
  runtime?: string | null
  model?: string | null
  effort?: string | null
  nativeAgent?: string | null
  launchArgs: string[]
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.ApplyCanvasCommandsRequestDTO */
export interface ApplyCanvasCommandsRequestDTO {
  idempotencyKey: string
  commands: CanvasCommandDTO[]
}

/** Java：fun.fengwk.kkstudio.workspace.dto.BranchCreatedDTO */
export interface BranchCreatedDTO {
  sessionId: string
  threadId: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO.CreateNode */
export interface CanvasCommandCreateNode {
  type: 'CREATE_NODE'
  nodeId: string
  name: string
  transform: CanvasTransformDTO
  resources: CanvasResourceInputDTO[]
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO.RenameNode */
export interface CanvasCommandRenameNode {
  type: 'RENAME_NODE'
  nodeId: string
  expectedName: string
  name: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO.SetNodeResources */
export interface CanvasCommandSetNodeResources {
  type: 'SET_NODE_RESOURCES'
  nodeId: string
  expectedResourceIds: string[]
  resources: CanvasResourceInputDTO[]
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO.SetNodeFunction */
export interface CanvasCommandSetNodeFunction {
  type: 'SET_NODE_FUNCTION'
  nodeId: string
  expectedFunction?: CanvasFunctionDTO | null
  function?: CanvasFunctionDTO | null
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO.SetNodeGroup */
export interface CanvasCommandSetNodeGroup {
  type: 'SET_NODE_GROUP'
  nodeId: string
  expectedGroupId?: string | null
  groupId?: string | null
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO.DeleteNode */
export interface CanvasCommandDeleteNode {
  type: 'DELETE_NODE'
  nodeId: string
  expectedResourceIds: string[]
  expectedFunction?: CanvasFunctionDTO | null
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO.UpdateNodeTransform */
export interface CanvasCommandUpdateNodeTransform {
  type: 'UPDATE_NODE_TRANSFORM'
  nodeId: string
  transform: CanvasTransformDTO
  expectedTransform?: CanvasTransformDTO | null
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO.CreateGroup */
export interface CanvasCommandCreateGroup {
  type: 'CREATE_GROUP'
  groupId: string
  title: string
  transform: CanvasTransformDTO
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO.RenameGroup */
export interface CanvasCommandRenameGroup {
  type: 'RENAME_GROUP'
  groupId: string
  expectedTitle: string
  title: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO.UpdateGroupTransform */
export interface CanvasCommandUpdateGroupTransform {
  type: 'UPDATE_GROUP_TRANSFORM'
  groupId: string
  transform: CanvasTransformDTO
  expectedTransform?: CanvasTransformDTO | null
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO.DeleteGroup */
export interface CanvasCommandDeleteGroup {
  type: 'DELETE_GROUP'
  groupId: string
  expectedMemberNodeIds: string[]
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasCommandDTO */
export type CanvasCommandDTO =
  | CanvasCommandCreateNode
  | CanvasCommandRenameNode
  | CanvasCommandSetNodeResources
  | CanvasCommandSetNodeFunction
  | CanvasCommandSetNodeGroup
  | CanvasCommandDeleteNode
  | CanvasCommandUpdateNodeTransform
  | CanvasCommandCreateGroup
  | CanvasCommandRenameGroup
  | CanvasCommandUpdateGroupTransform
  | CanvasCommandDeleteGroup

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasConflictDTO.TargetMissing */
export interface CanvasConflictTargetMissing {
  type: 'TARGET_MISSING'
  targetId: string
  target: CanvasConflictTarget
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasConflictDTO.TargetPresent */
export interface CanvasConflictTargetPresent {
  type: 'TARGET_PRESENT'
  targetId: string
  target: CanvasConflictTarget
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasConflictDTO.StaleNode */
export interface CanvasConflictStaleNode {
  type: 'STALE_NODE'
  nodeId: string
  group: CanvasConflictNodeGroup
  current: CanvasResourceNodeDTO
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasConflictDTO.StaleGroup */
export interface CanvasConflictStaleGroup {
  type: 'STALE_GROUP'
  groupId: string
  current: CanvasGroupDTO
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasConflictDTO.NodeRunning */
export interface CanvasConflictNodeRunning {
  type: 'NODE_RUNNING'
  nodeId: string
  run: CanvasFunctionRunDTO
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasConflictDTO.NodeReferenced */
export interface CanvasConflictNodeReferenced {
  type: 'NODE_REFERENCED'
  nodeId: string
  referencingNodeIds: string[]
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasConflictDTO */
export type CanvasConflictDTO =
  | CanvasConflictTargetMissing
  | CanvasConflictTargetPresent
  | CanvasConflictStaleNode
  | CanvasConflictStaleGroup
  | CanvasConflictNodeRunning
  | CanvasConflictNodeReferenced

/** Java：fun.fengwk.kkstudio.canvas.CanvasConflict.NodeGroup */
export type CanvasConflictNodeGroup =
  | 'NAME'
  | 'RESOURCES'
  | 'FUNCTION'
  | 'MEMBERSHIP'
  | 'LAYOUT'

export const CANVAS_CONFLICT_NODE_GROUP_VALUES: readonly CanvasConflictNodeGroup[] = [
  'NAME',
  'RESOURCES',
  'FUNCTION',
  'MEMBERSHIP',
  'LAYOUT',
]

/** Java：fun.fengwk.kkstudio.canvas.CanvasConflict.Target */
export type CanvasConflictTarget =
  | 'NODE'
  | 'GROUP'

export const CANVAS_CONFLICT_TARGET_VALUES: readonly CanvasConflictTarget[] = [
  'NODE',
  'GROUP',
]

/** Java：fun.fengwk.kkstudio.workspace.dto.CanvasCreateDTO */
export interface CanvasCreateDTO {
  folderId: string
  title: string
  expectedTreeVersion: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasDocumentDTO */
export interface CanvasDocumentDTO {
  id: string
  title: string
  revision: string
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasFunctionCancelRequestDTO */
export interface CanvasFunctionCancelRequestDTO {
  requestId: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasFunctionDTO */
export interface CanvasFunctionDTO {
  name: string
  args: unknown
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasFunctionDefinitionDTO */
export interface CanvasFunctionDefinitionDTO {
  name: string
  description?: string | null
  argsSchema: unknown
  outputs: CanvasFunctionOutputDTO[]
  referencePolicy?: CanvasFunctionReferencePolicyDTO | null
  available?: boolean | null
  version: CanvasFunctionVersionDTO
  unavailableReason: string | null
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasFunctionOutputDTO */
export interface CanvasFunctionOutputDTO {
  kind: CanvasResourceKind
  name?: string | null
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasFunctionReferencePolicyDTO */
export interface CanvasFunctionReferencePolicyDTO {
  allowedKinds: CanvasResourceKind[]
  maxReferences?: number | null
  maxByKind?: Record<string, number> | null
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasFunctionRunDTO */
export interface CanvasFunctionRunDTO {
  nodeId: string
  requestId: string
  status: CanvasFunctionRunStatus
  stage: string
  error: string | null
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasFunctionRunRequestDTO */
export interface CanvasFunctionRunRequestDTO {
  requestId: string
  expectedVersion: CanvasFunctionVersionDTO
}

/** Java：fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus */
export type CanvasFunctionRunStatus =
  | 'READY'
  | 'RUNNING'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'
  | 'UNKNOWN'

export const CANVAS_FUNCTION_RUN_STATUS_VALUES: readonly CanvasFunctionRunStatus[] = [
  'READY',
  'RUNNING',
  'SUCCEEDED',
  'FAILED',
  'CANCELLED',
  'UNKNOWN',
]

/** Java：fun.fengwk.kkstudio.canvas.CanvasFunctionUnknownResolution */
export type CanvasFunctionUnknownResolution =
  | 'RESUME'
  | 'FAILED'
  | 'CANCELLED'

export const CANVAS_FUNCTION_UNKNOWN_RESOLUTION_VALUES: readonly CanvasFunctionUnknownResolution[] = [
  'RESUME',
  'FAILED',
  'CANCELLED',
]

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasFunctionUnknownResolutionDTO */
export interface CanvasFunctionUnknownResolutionDTO {
  requestId: string
  resolution: CanvasFunctionUnknownResolution
  verification: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasFunctionVersionDTO */
export interface CanvasFunctionVersionDTO {
  definitionFingerprint: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasGroupDTO */
export interface CanvasGroupDTO {
  id: string
  canvasId: string
  title: string
  transform: CanvasTransformDTO
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasGroupPatchDTO.Upsert */
export interface CanvasGroupPatchUpsert {
  type: 'UPSERT'
  group: CanvasGroupDTO
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasGroupPatchDTO.Remove */
export interface CanvasGroupPatchRemove {
  type: 'REMOVE'
  groupId: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasGroupPatchDTO */
export type CanvasGroupPatchDTO =
  | CanvasGroupPatchUpsert
  | CanvasGroupPatchRemove

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasNodePatchDTO.Upsert */
export interface CanvasNodePatchUpsert {
  type: 'UPSERT'
  node: CanvasResourceNodeDTO
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasNodePatchDTO.Remove */
export interface CanvasNodePatchRemove {
  type: 'REMOVE'
  nodeId: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasNodePatchDTO */
export type CanvasNodePatchDTO =
  | CanvasNodePatchUpsert
  | CanvasNodePatchRemove

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasPatchDTO */
export interface CanvasPatchDTO {
  revision: string
  groups: CanvasGroupPatchDTO[]
  nodes: CanvasNodePatchDTO[]
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasPresignedUrlDTO */
export interface CanvasPresignedUrlDTO {
  method: string
  url: string
  headers: Record<string, string>
  expiresAt: number
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasReferenceDTO */
export interface CanvasReferenceDTO {
  canvasId: string
  sourceNodeId: string
  targetNodeId: string
  index: number
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasResourceDTO.Text */
export interface CanvasResourceText {
  type: 'TEXT'
  id: string
  canvasId: string
  ownerNodeId: string
  resourceIndex: number
  name: string
  textContent: string
  kind: CanvasResourceKind
  createdAt: number
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasResourceDTO.Blob */
export interface CanvasResourceBlob {
  type: 'BLOB'
  id: string
  canvasId: string
  ownerNodeId: string
  resourceIndex: number
  blobId: string
  name: string
  kind: CanvasResourceKind
  mediaType: string
  sizeBytes: string | null
  width: number | null
  height: number | null
  durationMs: string | null
  createdAt: number
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasResourceDTO */
export type CanvasResourceDTO =
  | CanvasResourceText
  | CanvasResourceBlob

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasResourceInputDTO.Keep */
export interface CanvasResourceInputKeep {
  type: 'KEEP'
  resourceId: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasResourceInputDTO.Text */
export interface CanvasResourceInputText {
  type: 'TEXT'
  name: string
  textContent: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasResourceInputDTO.Blob */
export interface CanvasResourceInputBlob {
  type: 'BLOB'
  name: string
  uploadId: string
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasResourceInputDTO */
export type CanvasResourceInputDTO =
  | CanvasResourceInputKeep
  | CanvasResourceInputText
  | CanvasResourceInputBlob

/** Java：fun.fengwk.kkstudio.canvas.function.CanvasResourceKind */
export type CanvasResourceKind =
  | 'IMAGE'
  | 'VIDEO'
  | 'AUDIO'
  | 'TEXT'

export const CANVAS_RESOURCE_KIND_VALUES: readonly CanvasResourceKind[] = [
  'IMAGE',
  'VIDEO',
  'AUDIO',
  'TEXT',
]

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasResourceNodeDTO */
export interface CanvasResourceNodeDTO {
  id: string
  canvasId: string
  name: string
  transform: CanvasTransformDTO
  groupId: string | null
  resources: CanvasResourceDTO[]
  function: CanvasFunctionDTO | null
  run: CanvasFunctionRunDTO | null
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasSnapshotDTO */
export interface CanvasSnapshotDTO {
  document: CanvasDocumentDTO
  nodes: CanvasResourceNodeDTO[]
  groups: CanvasGroupDTO[]
  references: CanvasReferenceDTO[]
}

/** Java：fun.fengwk.kkstudio.canvas.dto.CanvasTransformDTO */
export interface CanvasTransformDTO {
  x: number
  y: number
  width: number
  height: number
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceAgentDTO */
export interface ChatSpaceAgentDTO {
  id: string
  name: string
  description?: string | null
  driver: string
  runtime?: string | null
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceArchiveDTO */
export interface ChatSpaceArchiveDTO {
  archived: boolean
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceAssetDTO */
export interface ChatSpaceAssetDTO {
  id: string
  name: string
  ownerId: string
  online: boolean
  sharedInSpace: boolean
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceCanvasCreateDTO */
export interface ChatSpaceCanvasCreateDTO {
  groupId?: string | null
  title: string
  expectedTreeVersion: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceCanvasCreatedDTO */
export interface ChatSpaceCanvasCreatedDTO {
  canvasId: string
  treeVersion: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceCanvasPatchDTO */
export interface ChatSpaceCanvasPatchDTO {
  title: string
  expectedTreeVersion: string
  expectedRevision: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceCreateDTO */
export interface ChatSpaceCreateDTO {
  title: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceDTO */
export interface ChatSpaceDTO {
  id: string
  title: string
  defaultForUserId?: string | null
  archivedAt?: number | null
  version: string
  treeVersion: string
}

/** Java：fun.fengwk.kkstudio.platform.orchestration.ChatSpaceDirectoryInputs.User */
export interface ChatSpaceDirectoryInputsUser {
  id: string
  username: string
}

/** Java：fun.fengwk.kkstudio.chatspace.ChatSpaceForks.Created */
export interface ChatSpaceForksCreated {
  sessionId: string
  threadId: string
  treeVersion: string
}

/** Java：fun.fengwk.kkstudio.chatspace.ChatSpaceForks.Request */
export interface ChatSpaceForksRequest {
  sourceSessionId: string
  sourceThreadId: string
  turnEndEntryId: string
  title: string
  environmentId: string
  cwd: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupCreateDTO */
export interface ChatSpaceGroupCreateDTO {
  parentId?: string | null
  name: string
  expectedTreeVersion: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupCreatedDTO */
export interface ChatSpaceGroupCreatedDTO {
  id: string
  treeVersion: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupPatchDTO */
export interface ChatSpaceGroupPatchDTO {
  name: string
  expectedTreeVersion: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupPositionDTO */
export interface ChatSpaceGroupPositionDTO {
  parentId?: string | null
  position: number
  expectedTreeVersion: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceItemPositionDTO */
export interface ChatSpaceItemPositionDTO {
  groupId?: string | null
  position: number
  expectedTreeVersion: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMemberDTO */
export interface ChatSpaceMemberDTO {
  userId: string
  role: ChatSpaceRelationsRole
  username?: string | null
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMemberRequestDTO */
export interface ChatSpaceMemberRequestDTO {
  role: ChatSpaceRelationsRole
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpacePatchDTO */
export interface ChatSpacePatchDTO {
  title: string
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Role */
export type ChatSpaceRelationsRole =
  | 'OWNER'
  | 'MEMBER'

export const CHAT_SPACE_RELATIONS_ROLE_VALUES: readonly ChatSpaceRelationsRole[] = [
  'OWNER',
  'MEMBER',
]

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO */
export interface ChatSpaceTreeDTO {
  treeVersion: string
  groups: ChatSpaceTreeGroup[]
  items: ChatSpaceTreeItem[]
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Group */
export interface ChatSpaceTreeGroup {
  id: string
  parentId?: string | null
  name: string
  position: number
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Item */
export interface ChatSpaceTreeItem {
  id: string
  groupId?: string | null
  position: number
  kind: string
  harnessSessionId?: string | null
  canvasId?: string | null
  canvasTitle?: string | null
  environmentId?: string | null
  cwd?: string | null
  createdByUserId: string
}

/** Java：fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeVersionDTO */
export interface ChatSpaceTreeVersionDTO {
  treeVersion: string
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
  | 'environments'
  | 'plugins'

export const CONFIG_SYNC_KIND_VALUES: readonly ConfigSyncKind[] = [
  'providers',
  'models',
  'agents',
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
  kind?: ConfigSyncKind | null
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

/** Java：fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO */
export interface DaemonConfigDTO {
  studioUrl: string
  bashExecutable?: string | null
  lsp?: DaemonLspConfiguration | null
  proxyUrl?: string | null
  mcpServers?: Record<string, DaemonMcpServerConfiguration> | null
  builtinAgentsMdPath?: string | null
  localAgent?: DaemonLocalAgentConfiguration | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.DaemonLocalAgentConfiguration */
export interface DaemonLocalAgentConfiguration {
  maxConcurrentSessions: number
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.DaemonLspConfiguration */
export interface DaemonLspConfiguration {
  servers: Record<string, DaemonLspServerConfiguration>
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.DaemonLspServerConfiguration */
export interface DaemonLspServerConfiguration {
  command: string[]
  extensions?: string[] | null
  rootMarkers?: string[] | null
  firstMatchMarkers?: string[] | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.DaemonMcpServerConfiguration */
export interface DaemonMcpServerConfiguration {
  type: string
  command?: string | null
  args?: string[] | null
  url?: string | null
  secretConfigured?: Record<string, boolean> | null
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
  | 'COMPACTION'
  | 'TURN_END'
  | 'NOTIFICATION'
  | 'SETTINGS'
  | 'FORK'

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
  'COMPACTION',
  'TURN_END',
  'NOTIFICATION',
  'SETTINGS',
  'FORK',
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
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO */
export interface EnvironmentCreateDTO {
  name: string
  note?: string | null
  daemonConfig: DaemonConfigDTO
  mcpSecretPatch?: Record<string, McpSecretUpdateDTO> | null
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO */
export interface EnvironmentDTO {
  id: string
  name: string
  note?: string | null
  daemonConfig: DaemonConfigDTO
  archivedAt?: number | null
  status: EnvironmentStatus
  ready: boolean
  statusExpiresAt: number | null
  lastSeenAt?: number | null
  operatingSystem?: DaemonOperatingSystem | null
  timeZone?: string | null
  userName?: string | null
  homeDirectory?: string | null
  daemonVersion?: string | null
  capabilities: LiveEnvironmentCapabilityDTO[]
  version: string
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventDTO */
export interface EnvironmentEventDTO {
  occurredAt: number
  level: EnvironmentEventLevel
  type: EnvironmentEventType
  message: string
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventLevel */
export type EnvironmentEventLevel =
  | 'INFO'
  | 'WARN'

export const ENVIRONMENT_EVENT_LEVEL_VALUES: readonly EnvironmentEventLevel[] = [
  'INFO',
  'WARN',
]

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventType */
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

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeManagedWindowDTO */
export interface EnvironmentIdeManagedWindowDTO {
  viewId: string
  directoryName: string | null
  state: EnvironmentIdeViewState
  releaseDeferred: boolean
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
  chatSpaceId?: string | null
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
  chatSpaceId?: string | null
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
  chatSpaceId?: string | null
}

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO */
export type EnvironmentIdeOpenViewDTO =
  | EnvironmentIdeOpenViewCreate
  | EnvironmentIdeOpenViewResume
  | EnvironmentIdeOpenViewRecover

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
  bindingEpoch: string
  directory?: string | null
  workspacePath: string
  state: EnvironmentIdeViewState
  requiresResume: boolean
  entryUrl: string | null
  entryExpiresAt: number | null
}

/** Java：fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewState */
export type EnvironmentIdeViewState =
  | 'OPEN'
  | 'CLOSING'

export const ENVIRONMENT_IDE_VIEW_STATE_VALUES: readonly EnvironmentIdeViewState[] = [
  'OPEN',
  'CLOSING',
]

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

/** Java：fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSummaryDTO */
export interface EnvironmentSummaryDTO {
  id: string
  name: string
  status: EnvironmentStatus
  ready: boolean
  statusExpiresAt?: number | null
  capabilities: string[]
}

/** Java：fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport */
export type EnvironmentSupport =
  | 'NONE'
  | 'ROUTED'
  | 'REQUIRED'

export const ENVIRONMENT_SUPPORT_VALUES: readonly EnvironmentSupport[] = [
  'NONE',
  'ROUTED',
  'REQUIRED',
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
  daemonConfig: DaemonConfigDTO
  mcpSecretPatch?: Record<string, McpSecretUpdateDTO> | null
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
  | 'LOCAL_TURN'

export const EXECUTION_EXIT_KIND_VALUES: readonly ExecutionExitKind[] = [
  'DRIVER',
  'TOOL',
  'REMOTE',
  'LOCAL_TURN',
]

/** Java：fun.fengwk.kkstudio.workspace.dto.FolderCreateDTO */
export interface FolderCreateDTO {
  parentId?: string | null
  name: string
  expectedTreeVersion: string
}

/** Java：fun.fengwk.kkstudio.workspace.dto.FolderCreatedDTO */
export interface FolderCreatedDTO {
  id: string
  treeVersion: string
}

/** Java：fun.fengwk.kkstudio.workspace.dto.FolderPatchDTO */
export interface FolderPatchDTO {
  name?: string | null
  parentId?: string | null
  beforeId?: string | null
  expectedTreeVersion?: string | null
}

/** Java：fun.fengwk.kkstudio.workspace.dto.ForkCreatedDTO */
export interface ForkCreatedDTO {
  sessionId: string
  threadId: string
  treeVersion: string
}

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

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessAgentMessageContentDTO */
export interface HarnessAgentMessageContentDTO {
  type: HarnessAgentMessageContentType
  text?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessAgentMessageContentDTO.Type */
export type HarnessAgentMessageContentType =
  | 'text'
  | 'thinking'

export const HARNESS_AGENT_MESSAGE_CONTENT_TYPE_VALUES: readonly HarnessAgentMessageContentType[] = [
  'text',
  'thinking',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessAssistantErrorDTO */
export interface HarnessAssistantErrorDTO {
  code: string
  message: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessBranchSettingsDTO */
export interface HarnessBranchSettingsDTO {
  agentName: string
  execution: HarnessExecutionSelectionDTO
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
  invocationId: string
  attempt: number
  kind: ExecutionExitKind
  registeredAt: number
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.HarnessExecutionSelectionDTO */
export interface HarnessExecutionSelectionDTO {
  driver: string
  settings: unknown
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

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessManualCompactionDTO */
export interface HarnessManualCompactionDTO {
  available: boolean
  disabledReason: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO.CacheControlDTO */
export interface HarnessModelRequestDebugCacheControlDTO {
  retention: PromptCacheRetention
  key: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO */
export interface HarnessModelRequestDebugDTO {
  kind: HarnessModelRequestDebugKind
  generatedAt: number
  model: HarnessModelSelectionDTO
  environmentName: string | null
  systemInstruction: string
  tools: HarnessModelRequestDebugToolDTO[]
  subagents: HarnessModelRequestDebugSubagentDTO[]
  cacheControl: HarnessModelRequestDebugCacheControlDTO | null
  planningError: string | null
  frozenInvocation: HarnessModelRequestDebugFrozenInvocationDTO | null
  historySummary?: unknown | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO.FrozenInvocationDTO */
export interface HarnessModelRequestDebugFrozenInvocationDTO {
  kind: HarnessModelRequestDebugFrozenInvocationFrozenKind
  generationId: string
  attempt: number
  requestJson: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO.FrozenInvocationDTO.FrozenKind */
export type HarnessModelRequestDebugFrozenInvocationFrozenKind = 'FROZEN_INVOCATION'

export const HARNESS_MODEL_REQUEST_DEBUG_FROZEN_INVOCATION_FROZEN_KIND_VALUES: readonly HarnessModelRequestDebugFrozenInvocationFrozenKind[] = [
  'FROZEN_INVOCATION',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO.Kind */
export type HarnessModelRequestDebugKind = 'NEXT_REQUEST_PREVIEW'

export const HARNESS_MODEL_REQUEST_DEBUG_KIND_VALUES: readonly HarnessModelRequestDebugKind[] = [
  'NEXT_REQUEST_PREVIEW',
]

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugRequestDTO */
export interface HarnessModelRequestDebugRequestDTO {
  model: HarnessModelSelectionDTO
  environmentName?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO.SubagentDTO */
export interface HarnessModelRequestDebugSubagentDTO {
  name: string
  description: string
  tools: string[]
  skills: string[]
  subagents: string[]
  configuration: unknown
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO.ToolDTO */
export interface HarnessModelRequestDebugToolDTO {
  name: string
  description: string
  inputSchema: unknown
  environmentSupport: EnvironmentSupport
  provenance: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessModelSelectionDTO */
export interface HarnessModelSelectionDTO {
  modelName: string
  variant?: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessProviderRequestPreviewDTO */
export interface HarnessProviderRequestPreviewDTO {
  kind: HarnessProviderRequestPreviewKind
  generatedAt: number
  providerType?: string | null
  modelName?: string | null
  bodyByteSize: number
  bodyJson: string
  sourceHeadEntryId?: string | null
  notice: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessProviderRequestPreviewDTO.Kind */
export type HarnessProviderRequestPreviewKind = 'HISTORICAL_REQUEST_PREVIEW'

export const HARNESS_PROVIDER_REQUEST_PREVIEW_KIND_VALUES: readonly HarnessProviderRequestPreviewKind[] = [
  'HISTORICAL_REQUEST_PREVIEW',
]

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

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessSessionEntryPageDTO */
export interface HarnessSessionEntryPageDTO {
  items: HarnessSessionEntryDTO[]
  nextCursor: string | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessStoppedThreadReceiptDTO */
export interface HarnessStoppedThreadReceiptDTO {
  threadId: string
  stopRequestId: string
  stoppedTurnEndEntryId: string | null
  cancelledCommandCount: number
  cancelledInputs: HarnessCancelledInputDTO[]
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
  expectedVersion: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactResultDTO */
export interface HarnessThreadCompactResultDTO {
  thread: HarnessThreadDTO
  turnStartEntryId: string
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
  nextCommandSequence: string
  version: string
  status: ThreadRuntimeStatus
  executionControl: ThreadExecutionControl
  branchSettings: HarnessBranchSettingsDTO
  createdAt: number
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO */
export interface HarnessThreadSnapshotDTO {
  version: string
  thread: HarnessThreadDTO
  activeTurnId?: string | null
  currentActorId?: string | null
  baseEntryId: string | null
  entries: HarnessSessionEntryDTO[]
  queuedCommands: HarnessThreadCommandDTO[]
  activeAssistantOutput: HarnessActiveAssistantOutputDTO | null
  generationFailures: HarnessGenerationFailureDTO[]
  toolInvocations: ToolInvocationDTO[]
  stopReceipts: HarnessStoppedThreadReceiptDTO[]
  unconfirmedExecutions: HarnessExecutionExitDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopDTO */
export interface HarnessThreadStopDTO {
  turnId: string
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
  threadId: string
  kind: ThreadKind
  parentThreadId: string | null
  name: string
  agentName: string
  execution: HarnessExecutionSelectionDTO
  status: ThreadRuntimeStatus
  executionControl: ThreadExecutionControl
  turnCount: number
  toolCallCount: number
  outcome: TurnEndOutcome | null
  updatedAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadYoloUpdateDTO */
export interface HarnessThreadYoloUpdateDTO {
  turnId: string
  yoloEnabled: boolean
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessToolApprovalDTO */
export interface HarnessToolApprovalDTO {
  turnId: string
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
  turnId: string
  questionId: string
  answers: (string[])[]
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessToolInputDTO.Decline */
export interface HarnessToolInputDecline {
  type: 'DECLINE'
  submissionId: string
  turnId: string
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
  actor: string
  acceptedAt: number
  materialized: boolean
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnReceiptDTO */
export interface HarnessTurnReceiptDTO {
  sessionId: string
  threadId: string
  commandSequence: string
  turnId: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnSubmissionDTO */
export interface HarnessTurnSubmissionDTO {
  expectedHeadEntryId?: string | null
  agentId?: string | null
  modelOverride?: HarnessExecutionSelectionDTO | null
  turnId?: string | null
  contents: HarnessUserMessageContentDTO[]
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.HarnessUsageCostDTO */
export interface HarnessUsageCostDTO {
  currency: string
  amount: string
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
  blobId: string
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

/** Java：fun.fengwk.kkstudio.ide.browser.IdeBrowserUseIntentReply */
export interface IdeBrowserUseIntentReply {
  matched: boolean
}

/** Java：fun.fengwk.kkstudio.ide.browser.IdeBrowserUseSnapshot */
export interface IdeBrowserUseSnapshot {
  eventNodeId: string
  connectionId: string
  browserSessionId: string
  userId: string
  revision: string
  views: IdeBrowserUseSnapshotView[]
}

/** Java：fun.fengwk.kkstudio.ide.browser.IdeBrowserUseSnapshot.View */
export interface IdeBrowserUseSnapshotView {
  environmentId: string
  viewId: string
  claimId: string
  bindingEpoch: string
}

/** Java：fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission.Decision */
export type IdeOpenAdmissionDecision =
  | 'FIRST'
  | 'REPLAY'

export const IDE_OPEN_ADMISSION_DECISION_VALUES: readonly IdeOpenAdmissionDecision[] = [
  'FIRST',
  'REPLAY',
]

/** Java：fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission.Result */
export interface IdeOpenAdmissionResult {
  decision: IdeOpenAdmissionDecision
  daemonInstanceId: string
}

/** Java：fun.fengwk.kkstudio.platform.settings.dto.ImageInputSettingsDTO */
export interface ImageInputSettingsDTO {
  imageTier: string
  maxImagesPerRequest: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO.Input */
export interface InteractionInput {
  type: 'INPUT'
  toolInvocationId: string
  threadId: string
  sessionId: string
  rootThreadId: string
  source: InteractionSourceDTO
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
  source: InteractionSourceDTO
  turnId: string
  questionId: string
  argumentsJson: string
  createdAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO.Approval */
export interface InteractionApproval {
  type: 'APPROVAL'
  toolInvocationId: string
  threadId: string
  sessionId: string
  rootThreadId: string
  source: InteractionSourceDTO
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
  source: InteractionSourceDTO
  environmentId: string
  environmentName: string
  waitingCount: number
  createdAt: number
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO */
export type InteractionDTO =
  | InteractionInput
  | InteractionLocalQuestion
  | InteractionApproval
  | InteractionEnvironmentWait

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO */
export interface InteractionPageDTO {
  items: InteractionDTO[]
  nextCursor?: string | null
  total: number
  freshnessAt?: number | null
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.InteractionSourceDTO */
export interface InteractionSourceDTO {
  kind: string
  id: string
  title?: string | null
  link?: string | null
}

/** Java：fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy */
export type InvocationRetryBackoffStrategy =
  | 'FIXED'
  | 'EXPONENTIAL'

export const INVOCATION_RETRY_BACKOFF_STRATEGY_VALUES: readonly InvocationRetryBackoffStrategy[] = [
  'FIXED',
  'EXPONENTIAL',
]

/** Java：fun.fengwk.kkstudio.platform.environment.dto.LiveEnvironmentCapabilityDTO */
export interface LiveEnvironmentCapabilityDTO {
  id: string
}

/** Java：fun.fengwk.kkstudio.platform.harness.local.LocalQuestionController.AnswerRequest */
export interface LocalQuestionControllerAnswerRequest {
  requestId: string
  questionId: string
  answer: unknown
}

/** Java：fun.fengwk.kkstudio.platform.environment.dto.McpSecretUpdateDTO */
export interface McpSecretUpdateDTO {
  env?: Record<string, SecretUpdate> | null
  headers?: Record<string, SecretUpdate> | null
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
  variants?: ModelVariantDTO[] | null
  defaultVariant?: string | null
  supportIssues: string[]
  pricingSupported: boolean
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
  fetchedAt?: number | null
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

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ModelSummaryDTO */
export interface ModelSummaryDTO {
  name: string
  type: string
  defaultVariant?: string | null
  variantIds: string[]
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

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthKindDTO.DeepLink */
export interface PluginAuthKindDeepLink {
  type: 'DEEP_LINK'
  regionCandidates: string[]
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthKindDTO.StaticKey */
export interface PluginAuthKindStaticKey {
  type: 'STATIC_KEY'
  secretField: string
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthKindDTO */
export type PluginAuthKindDTO =
  | PluginAuthKindDeepLink
  | PluginAuthKindStaticKey

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthPrepareDTO */
export interface PluginAuthPrepareDTO {
  authAttemptId: string
  loginUrl: string
}

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthPrepareRequestDTO */
export interface PluginAuthPrepareRequestDTO {
  region: string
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

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO.BrowserSession */
export type PluginConnectionCheckBrowserSession = 'UNKNOWN'

export const PLUGIN_CONNECTION_CHECK_BROWSER_SESSION_VALUES: readonly PluginConnectionCheckBrowserSession[] = [
  'UNKNOWN',
]

/** Java：fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO */
export interface PluginConnectionCheckDTO {
  pluginId: string
  appliedVersion: string
  checkedAt: number
  reachability: PluginConnectionCheckReachability
  authentication: PluginConnectionCheckAuthentication
  browserSession: PluginConnectionCheckBrowserSession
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
  canvasFunctionNames: string[]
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
  | 'UNSUPPORTED'

export const PROMPT_CACHE_STATE_VALUES: readonly PromptCacheState[] = [
  'CONFIGURABLE',
  'PROVIDER_MANAGED',
  'UNMANAGED',
  'UNSUPPORTED',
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
  promptCacheRetentions: PromptCacheRetention[]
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

/** Java：fun.fengwk.kkstudio.workspace.dto.ResourcePatchDTO */
export interface ResourcePatchDTO {
  title?: string | null
  folderId?: string | null
  beforeId?: string | null
  expectedTreeVersion?: string | null
}

/** Java：fun.fengwk.kkstudio.workspace.dto.ResourceRefDTO */
export interface ResourceRefDTO {
  kind: WorkspaceResourceKind
  id: string
  treeVersion: string
}

/** Java：fun.fengwk.kkstudio.workspace.dto.ScheduleDTO */
export interface ScheduleDTO {
  id: string
  title: string
  message: string
  enabled: boolean
  trigger: ScheduleTriggerDTO
  timeZone: string
  target: ScheduleTargetDTO
  runAsUserId: string
  nextDueAt?: number | null
  version: string
}

/** Java：fun.fengwk.kkstudio.workspace.dto.ScheduleDraftDTO */
export interface ScheduleDraftDTO {
  title: string
  message: string
  enabled?: boolean | null
  trigger: ScheduleTriggerDTO
  timeZone: string
  target: ScheduleTargetDTO
}

/** Java：fun.fengwk.kkstudio.workspace.dto.SchedulePatchDTO */
export interface SchedulePatchDTO {
  expectedVersion: string
  title?: string | null
  message?: string | null
  enabled?: boolean | null
  trigger?: ScheduleTriggerDTO | null
  timeZone?: string | null
  target?: ScheduleTargetDTO | null
  runAsSelf?: boolean | null
}

/** Java：fun.fengwk.kkstudio.workspace.dto.SchedulePreviewDTO */
export interface SchedulePreviewDTO {
  next: number[]
}

/** Java：fun.fengwk.kkstudio.workspace.dto.SchedulePreviewRequestDTO */
export interface SchedulePreviewRequestDTO {
  trigger: ScheduleTriggerDTO
  timeZone: string
}

/** Java：fun.fengwk.kkstudio.workspace.dto.ScheduleRunDTO */
export interface ScheduleRunDTO {
  id: string
  scheduledAt: number
  startedAt?: number | null
  timeZone: string
  actorUserId: string
  result: ScheduleRunResult
  reason?: string | null
  thread?: ScheduleRunThreadDTO | null
}

/** Java：fun.fengwk.kkstudio.workspace.dto.ScheduleRunPageDTO */
export interface ScheduleRunPageDTO {
  items: ScheduleRunDTO[]
  olderCursor?: string | null
}

/** Java：fun.fengwk.kkstudio.workspace.dto.ScheduleRunDTO.Result */
export type ScheduleRunResult =
  | 'SUBMITTED'
  | 'SKIPPED'
  | 'NOT_SUBMITTED'

export const SCHEDULE_RUN_RESULT_VALUES: readonly ScheduleRunResult[] = [
  'SUBMITTED',
  'SKIPPED',
  'NOT_SUBMITTED',
]

/** Java：fun.fengwk.kkstudio.workspace.dto.ScheduleRunThreadDTO */
export interface ScheduleRunThreadDTO {
  sessionId: string
  id: string
  title: string
}

/** Java：fun.fengwk.kkstudio.workspace.dto.ScheduleTargetDTO */
export interface ScheduleTargetDTO {
  type: ScheduleTargetType
  folderId?: string | null
  agentName?: string | null
  sessionId?: string | null
  sourceThreadId?: string | null
  turnEndEntryId?: string | null
  threadId?: string | null
}

/** Java：fun.fengwk.kkstudio.workspace.dto.ScheduleTargetDTO.Type */
export type ScheduleTargetType =
  | 'NEW_SESSION'
  | 'BRANCH'
  | 'CONTINUE'

export const SCHEDULE_TARGET_TYPE_VALUES: readonly ScheduleTargetType[] = [
  'NEW_SESSION',
  'BRANCH',
  'CONTINUE',
]

/** Java：fun.fengwk.kkstudio.workspace.dto.ScheduleTriggerDTO */
export interface ScheduleTriggerDTO {
  type: ScheduleTriggerType
  frequency?: ScheduleTriggerFrequency | null
  localDate?: string | null
  time?: string | null
  weekday?: string | null
  minute?: number | null
  cron?: string | null
}

/** Java：fun.fengwk.kkstudio.workspace.dto.ScheduleTriggerDTO.Frequency */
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

/** Java：fun.fengwk.kkstudio.workspace.dto.ScheduleTriggerDTO.Type */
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

/** Java：fun.fengwk.kkstudio.workspace.dto.SessionCreateDTO */
export interface SessionCreateDTO {
  folderId?: string | null
  agentName?: string | null
  message: HarnessUserMessageContentDTO[]
  modelSelection?: HarnessModelSelectionDTO | null
  environmentId?: string | null
  yoloEnabled?: boolean | null
}

/** Java：fun.fengwk.kkstudio.workspace.dto.SessionCreatedDTO */
export interface SessionCreatedDTO {
  sessionId: string
  threadId: string
  commandId: string
  treeVersion: string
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

/** Java：fun.fengwk.kkstudio.platform.account.StudioRole */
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
  compactionModel?: HarnessModelSelectionDTO | null
  compactionKeepRecentTokens: number
  subagentMaxDepth: number
  subagentMaxConcurrency: number
  subagentMaxTotalConcurrency: number
  subagentMaxTurns: number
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
  | 'BOOLEAN'
  | 'INTEGER'
  | 'INTEGER_LIST'
  | 'LONG'
  | 'TEXT'
  | 'TEXT_LIST'
  | 'ENUM'
  | 'MODEL_SELECTION'
  | 'PERMISSION'

export const SYSTEM_SETTINGS_SCHEMA_FIELD_TYPE_VALUES: readonly SystemSettingsSchemaFieldType[] = [
  'BOOLEAN',
  'INTEGER',
  'INTEGER_LIST',
  'LONG',
  'TEXT',
  'TEXT_LIST',
  'ENUM',
  'MODEL_SELECTION',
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
  canvasMediaProcessTimeoutMillis: string
  thumbnailMaxDimension: number
  thumbnailQuality: number
  imageTier: string
  temporaryResourceTtlSeconds: string
  temporaryResourceCleanupIntervalSeconds: string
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

/** Java：fun.fengwk.kkstudio.web.daemon.TempAttachmentArchiveController.ArchiveStatus */
export interface TempAttachmentArchiveControllerArchiveStatus {
  blobId?: string | null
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
  | 'SET_EXECUTION'
  | 'NOTIFICATION'

export const THREAD_COMMAND_TYPE_VALUES: readonly ThreadCommandType[] = [
  'USER_MESSAGE',
  'CUSTOM_MESSAGE',
  'SET_EXECUTION',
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
  | 'PLUGIN_TASK'

export const THREAD_KIND_VALUES: readonly ThreadKind[] = [
  'USER',
  'SUBAGENT',
  'COMPACTION',
  'PLUGIN_TASK',
]

/** Java：fun.fengwk.kkstudio.workspace.dto.ThreadRenameDTO */
export interface ThreadRenameDTO {
  title: string
  expectedVersion: string
}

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
  environmentSupport?: EnvironmentSupport | null
  provider: ToolProviderDTO
}

/** Java：fun.fengwk.kkstudio.platform.harness.dto.ToolInvocationDTO */
export interface ToolInvocationDTO {
  id: string
  threadId: string
  childThreadId: string | null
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
  | 'WAITING_CHILD'
  | 'READY'
  | 'RUNNING'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'
  | 'UNKNOWN'

export const TOOL_INVOCATION_STATUS_VALUES: readonly ToolInvocationStatus[] = [
  'WAITING_APPROVAL',
  'WAITING_INPUT',
  'WAITING_CHILD',
  'READY',
  'RUNNING',
  'SUCCEEDED',
  'FAILED',
  'CANCELLED',
  'UNKNOWN',
]

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderDTO */
export interface ToolProviderDTO {
  kind: ToolProviderKind
  id: string
  name: string
}

/** Java：fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderKind */
export type ToolProviderKind =
  | 'BUILTIN'
  | 'APP'

export const TOOL_PROVIDER_KIND_VALUES: readonly ToolProviderKind[] = [
  'BUILTIN',
  'APP',
]

/** Java：fun.fengwk.kkstudio.workspace.dto.TurnCutDTO */
export interface TurnCutDTO {
  sourceThreadId: string
  turnEndEntryId: string
  title: string
}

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

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceCreateDTO */
export interface WorkspaceCreateDTO {
  title: string
  rootFolderName: string
  defaultAgentName?: string | null
  defaultEnvironmentId?: string | null
  defaultYoloEnabled?: boolean | null
}

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceDTO */
export interface WorkspaceDTO {
  id: string
  title: string
  archivedAt?: number | null
  version: string
  defaultAgentName?: string | null
  defaultEnvironmentId?: string | null
  defaultYoloEnabled: boolean
}

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceFolderDTO */
export interface WorkspaceFolderDTO {
  id: string
  name: string
  children: WorkspaceFolderDTO[]
  resources: WorkspaceResourceDTO[]
}

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceMemberDTO */
export interface WorkspaceMemberDTO {
  userId: string
  username: string
  enabled: boolean
}

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspacePatchDTO */
export interface WorkspacePatchDTO {
  expectedVersion: string
  title?: string | null
  archived?: boolean | null
  defaultYoloEnabled?: boolean | null
  defaultAgentName?: string | null
  defaultEnvironmentId?: string | null
}

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceResourceDTO */
export interface WorkspaceResourceDTO {
  kind: WorkspaceResourceKind
  id: string
  title: string
  threads?: WorkspaceThreadDTO[] | null
}

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceResourceKind */
export type WorkspaceResourceKind =
  | 'SESSION'
  | 'CANVAS'

export const WORKSPACE_RESOURCE_KIND_VALUES: readonly WorkspaceResourceKind[] = [
  'SESSION',
  'CANVAS',
]

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceThreadDTO */
export interface WorkspaceThreadDTO {
  id: string
  title: string
  state: WorkspaceThreadState
  reason?: WorkspaceThreadStateReason | null
  version: string
  lastActivityAt: number
}

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceThreadPlacementDTO */
export interface WorkspaceThreadPlacementDTO {
  sessionId: string
  sessionTitle: string
  folderId: string
  title: string
  state: WorkspaceThreadState
  reason?: WorkspaceThreadStateReason | null
  version: string
}

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceThreadState */
export type WorkspaceThreadState =
  | 'NEEDS_YOU'
  | 'RUNNING'
  | 'WAITING'
  | 'FAILED'
  | 'IDLE'

export const WORKSPACE_THREAD_STATE_VALUES: readonly WorkspaceThreadState[] = [
  'NEEDS_YOU',
  'RUNNING',
  'WAITING',
  'FAILED',
  'IDLE',
]

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceThreadStateReason */
export type WorkspaceThreadStateReason = 'STOPPED'

export const WORKSPACE_THREAD_STATE_REASON_VALUES: readonly WorkspaceThreadStateReason[] = [
  'STOPPED',
]

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceTreeDTO */
export interface WorkspaceTreeDTO {
  treeVersion: string
  folders: WorkspaceFolderDTO[]
}

/** Java：fun.fengwk.kkstudio.workspace.dto.WorkspaceTreeVersionDTO */
export interface WorkspaceTreeVersionDTO {
  treeVersion: string
}

export interface ApiRoutes {
  'DELETE /api/admin/workspaces/{workspaceId}/members/{userId}': {
    path: { userId: string; workspaceId: string }
    response: void
  }
  'DELETE /api/chat-spaces/{spaceId}/agents/{id}': {
    path: { id: string; spaceId: string }
    response: void
  }
  'DELETE /api/chat-spaces/{spaceId}/canvases/{id}': {
    path: { id: string; spaceId: string }
    query: { expectedRevision: string; expectedTreeVersion: string }
    response: ChatSpaceTreeVersionDTO
  }
  'DELETE /api/chat-spaces/{spaceId}/environments/{id}': {
    path: { id: string; spaceId: string }
    response: void
  }
  'DELETE /api/chat-spaces/{spaceId}/groups/{groupId}': {
    path: { groupId: string; spaceId: string }
    query: { expectedTreeVersion: string }
    response: ChatSpaceTreeVersionDTO
  }
  'DELETE /api/chat-spaces/{spaceId}/members/{userId}': {
    path: { spaceId: string; userId: string }
    response: void
  }
  'DELETE /api/chat-spaces/{spaceId}/membership': {
    path: { spaceId: string }
    response: void
  }
  'DELETE /api/me/plugins/{pluginId}/auth': {
    path: { pluginId: string }
    response: void
  }
  'DELETE /api/platform/agents/{name}': {
    path: { name: string }
    query: { expectedVersion: string }
    response: void
  }
  'DELETE /api/platform/environments/{environmentId}': {
    path: { environmentId: string }
    query: { expectedVersion: string }
    response: void
  }
  'DELETE /api/platform/models/{*name}': {
    path: { name: string }
    query: { expectedVersion: string }
    response: void
  }
  'DELETE /api/platform/providers/{name}': {
    path: { name: string }
    query: { expectedVersion: string }
    response: void
  }
  'DELETE /api/platform/storage/uploads/{uploadId}': {
    path: { uploadId: string }
    response: void
  }
  'DELETE /api/workspaces/{workspaceId}/canvases/{canvasId}': {
    path: { canvasId: string; workspaceId: string }
    query: { expectedRevision: string; expectedTreeVersion: string }
    response: WorkspaceTreeVersionDTO
  }
  'DELETE /api/workspaces/{workspaceId}/folders/{folderId}': {
    path: { folderId: string; workspaceId: string }
    query: { expectedTreeVersion: string }
    response: WorkspaceTreeVersionDTO
  }
  'DELETE /api/workspaces/{workspaceId}/schedules/{id}': {
    path: { id: string; workspaceId: string }
    query: { expectedVersion: string }
    response: void
  }
  'DELETE /api/workspaces/{workspaceId}/sessions/{id}': {
    path: { id: string; workspaceId: string }
    query: { expectedTreeVersion: string }
    response: WorkspaceTreeVersionDTO
  }
  'DELETE /api/workspaces/{workspaceId}/threads/{id}': {
    path: { id: string; workspaceId: string }
    query: { expectedTreeVersion: string; expectedVersion: string }
    response: WorkspaceTreeVersionDTO
  }
  'GET /api/admin/workspaces': {
    response: WorkspaceDTO[]
  }
  'GET /api/admin/workspaces/{workspaceId}/members': {
    path: { workspaceId: string }
    response: WorkspaceMemberDTO[]
  }
  'GET /api/auth/me': {
    response: StudioAccountDTO
  }
  'GET /api/canvas/canvases/{canvasId}': {
    path: { canvasId: string }
    response: CanvasSnapshotDTO
  }
  'GET /api/canvas/canvases/{canvasId}/nodes/{nodeId}/function-run': {
    path: { canvasId: string; nodeId: string }
    response: CanvasFunctionRunDTO
  }
  'GET /api/canvas/functions': {
    response: CanvasFunctionDefinitionDTO[]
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
    response: ChatSpaceAssetDTO[]
  }
  'GET /api/chat-spaces/{spaceId}/members': {
    path: { spaceId: string }
    response: ChatSpaceMemberDTO[]
  }
  'GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/blobs/{blobId}/download': {
    path: { blobId: string; sessionId: string; spaceId: string }
    response: Blob
    responseType: 'blob'
  }
  'GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive': {
    path: { receiptId: string; sessionId: string; spaceId: string }
    response: TempAttachmentArchiveControllerArchiveStatus
  }
  'GET /api/chat-spaces/{spaceId}/tree': {
    path: { spaceId: string }
    response: ChatSpaceTreeDTO
  }
  'GET /api/chat-spaces/{spaceId}/user-directory': {
    path: { spaceId: string }
    response: ChatSpaceDirectoryInputsUser[]
  }
  'GET /api/harness/builtin/sessions/{sessionId}/entries/{entryId}/provider-request': {
    path: { entryId: string; sessionId: string }
    response: HarnessProviderRequestPreviewDTO
  }
  'GET /api/harness/interactions': {
    query: { cursor?: string; limit?: number; rootThreadId?: string }
    response: InteractionPageDTO
  }
  'GET /api/harness/sessions/{sessionId}/entries': {
    path: { sessionId: string }
    query: { cursor?: string; limit?: number }
    response: HarnessSessionEntryPageDTO
  }
  'GET /api/harness/sessions/{sessionId}/resources/{resourceId}': {
    path: { resourceId: string; sessionId: string }
    query: { download?: boolean }
    response: Blob
    responseType: 'blob'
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
  'GET /api/harness/threads/{threadId}/local-turns/{turnId}/question': {
    path: { threadId: string; turnId: string }
    response: unknown
  }
  'GET /api/harness/threads/{threadId}/tree': {
    path: { threadId: string }
    response: HarnessThreadTreeNodeDTO[]
  }
  'GET /api/ide/environments/{environmentId}/views': {
    path: { environmentId: string }
    response: EnvironmentIdeManagedWindowDTO[]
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
  'GET /api/platform/agent-summaries': {
    response: AgentSummaryDTO[]
  }
  'GET /api/platform/agents': {
    response: AgentDTO[]
  }
  'GET /api/platform/environment-summaries': {
    response: EnvironmentSummaryDTO[]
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
  'GET /api/platform/environments/{environmentId}/runtime': {
    path: { environmentId: string }
    response: EnvironmentRuntimeStatusDTO
  }
  'GET /api/platform/environments/{environmentId}/uninstall-script': {
    path: { environmentId: string }
    query: { os: DaemonOperatingSystem }
    response: string
    responseType: 'text'
  }
  'GET /api/platform/model-catalog': {
    query: { cursor?: string; limit?: number; query?: string }
    response: ModelCatalogPageDTO
  }
  'GET /api/platform/model-summaries': {
    response: ModelSummaryDTO[]
  }
  'GET /api/platform/models': {
    response: ModelDTO[]
  }
  'GET /api/platform/models/capabilities': {
    query: { modelId: string; providerName: string }
    response: ModelCapabilitiesDTO
  }
  'GET /api/platform/models/{*name}': {
    path: { name: string }
    response: ModelDTO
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
    query: { modelName?: string }
    response: ImageInputSettingsDTO
  }
  'GET /api/platform/settings/schema': {
    response: SystemSettingsSchemaDTO
  }
  'GET /api/platform/tools': {
    response: ToolCatalogEntryDTO[]
  }
  'GET /api/users': {
    response: StudioUserDTO[]
  }
  'GET /api/workspaces': {
    response: WorkspaceDTO[]
  }
  'GET /api/workspaces/{workspaceId}/schedules': {
    path: { workspaceId: string }
    response: ScheduleDTO[]
  }
  'GET /api/workspaces/{workspaceId}/schedules/{id}/runs': {
    path: { id: string; workspaceId: string }
    query: { before?: string }
    response: ScheduleRunPageDTO
  }
  'GET /api/workspaces/{workspaceId}/threads/{id}': {
    path: { id: string; workspaceId: string }
    response: WorkspaceThreadPlacementDTO
  }
  'GET /api/workspaces/{workspaceId}/tree': {
    path: { workspaceId: string }
    response: WorkspaceTreeDTO
  }
  'PATCH /api/admin/workspaces/{workspaceId}': {
    path: { workspaceId: string }
    body: WorkspacePatchDTO
    response: WorkspaceDTO
  }
  'PATCH /api/chat-spaces/{spaceId}': {
    path: { spaceId: string }
    body: ChatSpacePatchDTO
    response: ChatSpaceDTO
  }
  'PATCH /api/chat-spaces/{spaceId}/canvases/{id}': {
    path: { id: string; spaceId: string }
    body: ChatSpaceCanvasPatchDTO
    response: ChatSpaceTreeVersionDTO
  }
  'PATCH /api/chat-spaces/{spaceId}/groups/{groupId}': {
    path: { groupId: string; spaceId: string }
    body: ChatSpaceGroupPatchDTO
    response: ChatSpaceTreeVersionDTO
  }
  'PATCH /api/users/{id}': {
    path: { id: string }
    body: UpdateStudioUserRequestDTO
    response: StudioUserDTO
  }
  'PATCH /api/workspaces/{workspaceId}/folders/{folderId}': {
    path: { folderId: string; workspaceId: string }
    body: FolderPatchDTO
    response: WorkspaceTreeVersionDTO
  }
  'PATCH /api/workspaces/{workspaceId}/resources/{kind}/{id}': {
    path: { id: string; kind: WorkspaceResourceKind; workspaceId: string }
    body: ResourcePatchDTO
    response: WorkspaceTreeVersionDTO
  }
  'PATCH /api/workspaces/{workspaceId}/schedules/{id}': {
    path: { id: string; workspaceId: string }
    body: SchedulePatchDTO
    response: ScheduleDTO
  }
  'PATCH /api/workspaces/{workspaceId}/threads/{id}': {
    path: { id: string; workspaceId: string }
    body: ThreadRenameDTO
    response: WorkspaceThreadPlacementDTO
  }
  'POST /api/admin/workspaces': {
    body: WorkspaceCreateDTO
    response: WorkspaceDTO
  }
  'POST /api/auth/login': {
    body?: StudioLoginRequestDTO
    response: StudioAccountDTO
  }
  'POST /api/auth/logout': {
    response: void
  }
  'POST /api/canvas/canvases/{canvasId}/blobs/{blobId}/download-url': {
    path: { blobId: string; canvasId: string }
    query: { downloadName?: string }
    response: CanvasPresignedUrlDTO
  }
  'POST /api/canvas/canvases/{canvasId}/blobs/{blobId}/preview-url': {
    path: { blobId: string; canvasId: string }
    response: CanvasPresignedUrlDTO
  }
  'POST /api/canvas/canvases/{canvasId}/commands': {
    path: { canvasId: string }
    body: ApplyCanvasCommandsRequestDTO
    response: CanvasPatchDTO
  }
  'POST /api/canvas/canvases/{canvasId}/nodes/{nodeId}/function-run': {
    path: { canvasId: string; nodeId: string }
    body: CanvasFunctionRunRequestDTO
    response: CanvasFunctionRunDTO
  }
  'POST /api/canvas/canvases/{canvasId}/nodes/{nodeId}/function-run/cancel': {
    path: { canvasId: string; nodeId: string }
    body: CanvasFunctionCancelRequestDTO
    response: CanvasFunctionRunDTO
  }
  'POST /api/canvas/canvases/{canvasId}/nodes/{nodeId}/function-run/resolve': {
    path: { canvasId: string; nodeId: string }
    body: CanvasFunctionUnknownResolutionDTO
    response: CanvasFunctionRunDTO
  }
  'POST /api/chat-spaces': {
    body: ChatSpaceCreateDTO
    response: ChatSpaceDTO
  }
  'POST /api/chat-spaces/{spaceId}/canvases': {
    path: { spaceId: string }
    body: ChatSpaceCanvasCreateDTO
    response: ChatSpaceCanvasCreatedDTO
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
  'POST /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive': {
    path: { receiptId: string; sessionId: string; spaceId: string }
    response: TempAttachmentArchiveControllerArchiveStatus
  }
  'POST /api/daemon/bind': {
    response: EnvironmentBindResponseDTO
  }
  'POST /api/harness/builtin/threads/{threadId}/model-request-debug': {
    path: { threadId: string }
    body: HarnessModelRequestDebugRequestDTO
    response: HarnessModelRequestDebugDTO
  }
  'POST /api/harness/builtin/threads/{threadId}/stream-catchup': {
    path: { threadId: string }
    body: HarnessThreadStreamCatchupDTO
    response: void
  }
  'POST /api/harness/sessions/{sessionId}/blobs/{blobId}/download-url': {
    path: { blobId: string; sessionId: string }
    response: StoragePresignedUrlDTO
  }
  'POST /api/harness/sessions/{sessionId}/blobs/{blobId}/preview-url': {
    path: { blobId: string; sessionId: string }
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
  'POST /api/harness/threads/{threadId}/local-turns/{turnId}/question': {
    path: { threadId: string; turnId: string }
    body: LocalQuestionControllerAnswerRequest
    response: void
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
  'POST /api/ide/environments/{environmentId}/views/{viewId}/apply-mobile-layout': {
    path: { environmentId: string; viewId: string }
    body: EnvironmentIdeViewBindingDTO
    response: void
  }
  'POST /api/ide/environments/{environmentId}/views/{viewId}/attachments/{sessionId}/{resourceId}': {
    path: { environmentId: string; resourceId: string; sessionId: string; viewId: string }
    body: EnvironmentIdeViewBindingDTO
    response: void
  }
  'POST /api/ide/environments/{environmentId}/views/{viewId}/close': {
    path: { environmentId: string; viewId: string }
    body: EnvironmentIdeCloseViewDTO
    response: void
  }
  'POST /api/ide/environments/{environmentId}/views/{viewId}/focus-terminal': {
    path: { environmentId: string; viewId: string }
    body: EnvironmentIdeViewBindingDTO
    response: void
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
    response: PluginDTO
  }
  'POST /api/me/plugins/{pluginId}/auth/prepare': {
    path: { pluginId: string }
    body: PluginAuthPrepareRequestDTO
    response: PluginAuthPrepareDTO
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
  'POST /api/platform/agents/{agentId}/restore': {
    path: { agentId: string }
    body: AgentRestoreRequestDTO
    response: AgentDTO
  }
  'POST /api/platform/agents/{name}/archive': {
    path: { name: string }
    query: { expectedVersion: string }
    response: void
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
  'POST /api/platform/environments/{environmentId}/archive': {
    path: { environmentId: string }
    body: EnvironmentBindCodeRequestDTO
    response: EnvironmentDTO
  }
  'POST /api/platform/environments/{environmentId}/bind-codes': {
    path: { environmentId: string }
    body: EnvironmentBindCodeRequestDTO
    response: EnvironmentBindCodeDTO
  }
  'POST /api/platform/environments/{environmentId}/update-daemon': {
    path: { environmentId: string }
    response: EnvironmentUpdateStartDTO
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
  'POST /api/platform/storage/uploads': {
    body: StorageUploadReserveRequestDTO
    response: StorageUploadDTO
  }
  'POST /api/platform/storage/uploads/{uploadId}/complete': {
    path: { uploadId: string }
    response: StorageUploadDTO
  }
  'POST /api/users': {
    body: CreateStudioUserRequestDTO
    response: StudioUserDTO
  }
  'POST /api/workspaces/{workspaceId}/canvases': {
    path: { workspaceId: string }
    body: CanvasCreateDTO
    response: ResourceRefDTO
  }
  'POST /api/workspaces/{workspaceId}/folders': {
    path: { workspaceId: string }
    body: FolderCreateDTO
    response: FolderCreatedDTO
  }
  'POST /api/workspaces/{workspaceId}/schedules': {
    path: { workspaceId: string }
    body: ScheduleDraftDTO
    response: ScheduleDTO
  }
  'POST /api/workspaces/{workspaceId}/schedules/preview': {
    path: { workspaceId: string }
    body: SchedulePreviewRequestDTO
    response: SchedulePreviewDTO
  }
  'POST /api/workspaces/{workspaceId}/schedules/{id}/runs': {
    path: { id: string; workspaceId: string }
    response: ScheduleRunDTO
  }
  'POST /api/workspaces/{workspaceId}/sessions': {
    path: { workspaceId: string }
    body: SessionCreateDTO
    response: SessionCreatedDTO
  }
  'POST /api/workspaces/{workspaceId}/sessions/{id}/branches': {
    path: { id: string; workspaceId: string }
    body: TurnCutDTO
    response: BranchCreatedDTO
  }
  'POST /api/workspaces/{workspaceId}/sessions/{id}/forks': {
    path: { id: string; workspaceId: string }
    body: TurnCutDTO
    response: ForkCreatedDTO
  }
  'PUT /api/admin/workspaces/{workspaceId}/members/{userId}': {
    path: { userId: string; workspaceId: string }
    response: void
  }
  'PUT /api/auth/password': {
    body: StudioPasswordRequestDTO
    response: void
  }
  'PUT /api/chat-spaces/{spaceId}/agents/{id}': {
    path: { id: string; spaceId: string }
    response: void
  }
  'PUT /api/chat-spaces/{spaceId}/archive': {
    path: { spaceId: string }
    body: ChatSpaceArchiveDTO
    response: ChatSpaceDTO
  }
  'PUT /api/chat-spaces/{spaceId}/environments/{id}': {
    path: { id: string; spaceId: string }
    response: void
  }
  'PUT /api/chat-spaces/{spaceId}/groups/{groupId}/position': {
    path: { groupId: string; spaceId: string }
    body: ChatSpaceGroupPositionDTO
    response: ChatSpaceTreeVersionDTO
  }
  'PUT /api/chat-spaces/{spaceId}/items/{id}/position': {
    path: { id: string; spaceId: string }
    body: ChatSpaceItemPositionDTO
    response: ChatSpaceTreeVersionDTO
  }
  'PUT /api/chat-spaces/{spaceId}/members/{userId}': {
    path: { spaceId: string; userId: string }
    body: ChatSpaceMemberRequestDTO
    response: void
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
  'PUT /api/platform/agents/{name}': {
    path: { name: string }
    body: AgentUpdateDTO
    response: AgentDTO
  }
  'PUT /api/platform/environments/{environmentId}': {
    path: { environmentId: string }
    body: EnvironmentUpdateDTO
    response: EnvironmentDTO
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

export const API_RESPONSE_TYPES: Partial<Record<keyof ApiRoutes, 'text' | 'blob'>> = {
  'GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/blobs/{blobId}/download': 'blob',
  'GET /api/harness/sessions/{sessionId}/resources/{resourceId}': 'blob',
  'GET /api/platform/environments/{environmentId}/install-script': 'text',
  'GET /api/platform/environments/{environmentId}/uninstall-script': 'text',
}
