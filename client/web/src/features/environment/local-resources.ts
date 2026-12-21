import { request } from '@/shared/api/client'
import type {
  EnvironmentSkillDTO, EnvironmentLocalRuntimeDTO, EnvironmentSkillsRequestDTO,
  LocalRuntimeInventoryDTO, LocalRuntimeInventoryItem,
} from '@/shared/api/generated/contracts'

export type SkillItem = EnvironmentSkillDTO
export type LocalRuntime = EnvironmentLocalRuntimeDTO
export type EnvironmentSkillsActionRequest = EnvironmentSkillsRequestDTO
export type RuntimeInventory = LocalRuntimeInventoryDTO
export type RuntimeInventoryItem = LocalRuntimeInventoryItem
export type RuntimeInventoryKind = 'skills' | 'commands' | 'tools' | 'mcpServers' | 'models'

export interface DiscoverEnvironmentSkillsInput {
  repository: string
  ref?: string
  names?: string[]
  patterns?: string[]
}

export interface AddEnvironmentSkillsInput {
  repository: string
  ref?: string
  commit: string
  names: string[]
}

export interface CheckEnvironmentSkillsInput {
  names?: string[]
}

export interface UpdateEnvironmentSkillInput {
  name: string
  commit: string
  contentHash: string
}

export interface RemoveEnvironmentSkillInput {
  name: string
  contentHash: string
}

export const environmentResourceQueryKeys = {
  skills: (environmentId: string) => ['environments', 'skills', environmentId] as const,
  localRuntimes: (environmentId: string) => ['environments', 'local-runtimes', environmentId] as const,
}

const ENVIRONMENT_RESOURCE_READ_TIMEOUT_MS = 30_000
const ENVIRONMENT_RESOURCE_WRITE_TIMEOUT_MS = 120_000
const RUNTIME_INVENTORY_TIMEOUT_MS = 60_000

async function executeSkillsAction(
  environmentId: string,
  body: EnvironmentSkillsActionRequest,
  signal: AbortSignal | undefined,
  timeoutMs: number,
): Promise<SkillItem[]> {
  const response = await request('POST /api/platform/environments/{environmentId}/skills',
    { path: { environmentId }, body }, { signal, timeoutMs })
  return response.items
}

export function listEnvironmentSkills(
  environmentId: string,
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    { action: 'list' },
    signal,
    ENVIRONMENT_RESOURCE_READ_TIMEOUT_MS,
  )
}

export function discoverEnvironmentSkills(
  environmentId: string,
  input: DiscoverEnvironmentSkillsInput,
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    {
      action: 'discover',
      repository: input.repository,
      ref: input.ref,
      names: input.names,
      patterns: input.patterns,
    },
    signal,
    ENVIRONMENT_RESOURCE_READ_TIMEOUT_MS,
  )
}

export function addEnvironmentSkills(
  environmentId: string,
  input: AddEnvironmentSkillsInput,
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    {
      action: 'add',
      repository: input.repository,
      ref: input.ref,
      commit: input.commit,
      names: input.names,
    },
    signal,
    ENVIRONMENT_RESOURCE_WRITE_TIMEOUT_MS,
  )
}

export function checkEnvironmentSkills(
  environmentId: string,
  input: CheckEnvironmentSkillsInput = {},
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    { action: 'check', names: input.names },
    signal,
    ENVIRONMENT_RESOURCE_READ_TIMEOUT_MS,
  )
}

/** 单次只更新一个技能，并提交确认过的目标提交与当前内容摘要。 */
export function updateEnvironmentSkill(
  environmentId: string,
  input: UpdateEnvironmentSkillInput,
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    {
      action: 'update',
      names: [input.name],
      commit: input.commit,
      expected: { [input.name]: input.contentHash },
    },
    signal,
    ENVIRONMENT_RESOURCE_WRITE_TIMEOUT_MS,
  )
}

/** 单次只删除一个受管技能，并携带当前内容摘要防止覆盖其他修改。 */
export function removeEnvironmentSkill(
  environmentId: string,
  input: RemoveEnvironmentSkillInput,
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    {
      action: 'remove',
      names: [input.name],
      expected: { [input.name]: input.contentHash },
    },
    signal,
    ENVIRONMENT_RESOURCE_WRITE_TIMEOUT_MS,
  )
}

export function listLocalRuntimes(
  environmentId: string,
  signal?: AbortSignal,
): Promise<LocalRuntime[]> {
  return request('GET /api/platform/environments/{environmentId}/local-runtimes',
    { path: { environmentId } }, { signal, timeoutMs: ENVIRONMENT_RESOURCE_READ_TIMEOUT_MS })
}

export function getLocalRuntimeInventory(
  environmentId: string,
  runtime: string,
  input: { cwd: string; kind: RuntimeInventoryKind },
  signal?: AbortSignal,
): Promise<RuntimeInventory> {
  return request('POST /api/platform/environments/{environmentId}/local-runtimes/{runtime}/inventory',
    { path: { environmentId, runtime }, body: input },
    { signal, timeoutMs: RUNTIME_INVENTORY_TIMEOUT_MS })
}
