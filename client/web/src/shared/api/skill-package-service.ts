import { request } from '@/shared/api/client'
import type {
  SkillPackageDTO,
  SkillPackagePreviewDTO,
  SkillPackagePreviewRequestDTO,
  SkillPackageSaveRequestDTO,
} from '@/shared/api/generated/contracts'

/** 预览和保存都会读取上游仓库。 */
const UPSTREAM_TIMEOUT_MS = 180_000

export const skillPackageService = {
  list: (signal?: AbortSignal): Promise<SkillPackageDTO[]> =>
    request('GET /api/platform/skill-packages', {}, { signal }),

  preview: (body: SkillPackagePreviewRequestDTO, signal?: AbortSignal): Promise<SkillPackagePreviewDTO> =>
    request('POST /api/platform/skill-packages/preview', { body }, { signal, timeoutMs: UPSTREAM_TIMEOUT_MS }),

  save: (body: SkillPackageSaveRequestDTO): Promise<SkillPackageDTO> =>
    request('POST /api/platform/skill-packages', { body }, { timeoutMs: UPSTREAM_TIMEOUT_MS }),

  remove: ({ id, version }: SkillPackageDTO): Promise<void> =>
    request('DELETE /api/platform/skill-packages/{id}', { path: { id }, query: { expectedVersion: version } }),
}
