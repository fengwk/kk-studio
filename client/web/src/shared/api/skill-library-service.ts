import { ApiError, isConflictReason, request } from '@/shared/api/client'
import type {
  SkillRemovalConfirmationDTO,
  SkillRemovalDTO,
  SkillRepositoryDTO,
  SkillRepositoryPreviewDTO,
  SkillRepositoryPreviewRequestDTO,
  SkillRepositorySaveRequestDTO,
} from '@/shared/api/generated/contracts'

/** 预览和保存都会读取上游仓库。 */
const UPSTREAM_TIMEOUT_MS = 180_000

export const skillLibraryService = {
  list: (signal?: AbortSignal): Promise<SkillRepositoryDTO[]> =>
    request('GET /api/platform/skill-repositories', {}, { signal }),

  preview: (body: SkillRepositoryPreviewRequestDTO, signal?: AbortSignal): Promise<SkillRepositoryPreviewDTO> =>
    request('POST /api/platform/skill-repositories/preview', { body }, { signal, timeoutMs: UPSTREAM_TIMEOUT_MS }),

  save: (body: SkillRepositorySaveRequestDTO): Promise<SkillRepositoryDTO | undefined> =>
    request('POST /api/platform/skill-repositories', { body }, { timeoutMs: UPSTREAM_TIMEOUT_MS }),

  /** 空选择即删除整个仓库；未确认时由 409 返回受影响的技能与 Agent。 */
  remove: async (
    repository: Pick<SkillRepositoryDTO, 'id' | 'version'>,
    confirmedRemovals: SkillRemovalConfirmationDTO[] | null,
  ): Promise<void> => {
    await request('POST /api/platform/skill-repositories', {
      body: {
        repositoryId: repository.id,
        expectedVersion: repository.version,
        selectedPaths: [],
        confirmedRemovals,
      },
    })
  },
}

/** 确认清单缺失或已过期时，服务端随 409 返回最新的删除清单。 */
export function requiredSkillRemovals(error: unknown): SkillRemovalDTO[] | null {
  if (!isConflictReason(error, 'SKILL_REMOVAL_NOT_CONFIRMED')) return null
  const removals = (error as ApiError).errors?.removals
  return Array.isArray(removals) ? removals as SkillRemovalDTO[] : null
}

export function confirmSkillRemovals(removals: readonly SkillRemovalDTO[]): SkillRemovalConfirmationDTO[] {
  return removals.map(({ skillId, agents }) => ({ skillId, agentIds: agents.map(agent => agent.id) }))
}
