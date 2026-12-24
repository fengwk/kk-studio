import { request } from '@/shared/api/client'
import type {
  EnvironmentLocalRuntimeDTO, InstalledSkillDTO, LocalRuntimeInventoryDTO,
} from '@/shared/api/generated/contracts'

export type LocalRuntime = EnvironmentLocalRuntimeDTO
export type RuntimeInventory = LocalRuntimeInventoryDTO
export type RuntimeInventoryKind = 'skills' | 'commands' | 'tools' | 'mcpServers' | 'models'

export const environmentResourceQueryKeys = {
  installedSkills: (environmentId: string) => ['environments', 'installed-skills', environmentId] as const,
  localRuntimes: (environmentId: string) => ['environments', 'local-runtimes', environmentId] as const,
}

const ENVIRONMENT_RESOURCE_READ_TIMEOUT_MS = 30_000
/** 技能流跨节点读超时 60s，再加上回包余量。 */
const ENVIRONMENT_SKILLS_READ_TIMEOUT_MS = 75_000
/** 技能同步超时 210s，再加上回包余量。 */
const ENVIRONMENT_SKILL_SYNC_TIMEOUT_MS = 225_000
const RUNTIME_INVENTORY_TIMEOUT_MS = 60_000

export function listInstalledSkills(environmentId: string, signal?: AbortSignal): Promise<InstalledSkillDTO[]> {
  return request('GET /api/platform/environments/{environmentId}/installed-skills',
    { path: { environmentId } }, { signal, timeoutMs: ENVIRONMENT_SKILLS_READ_TIMEOUT_MS })
}

export function syncInstalledSkills(environmentId: string): Promise<InstalledSkillDTO[]> {
  return request('POST /api/platform/environments/{environmentId}/sync-skills',
    { path: { environmentId } }, { timeoutMs: ENVIRONMENT_SKILL_SYNC_TIMEOUT_MS })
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
