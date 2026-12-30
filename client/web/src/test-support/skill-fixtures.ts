import type { SkillRepositoryDTO } from '@/shared/api/generated/contracts'

export const SKILL_IDS = {
  review: '513',
  release: '514',
  docs: '515',
} as const

export function testSkillRepository(overrides: Partial<SkillRepositoryDTO> = {}): SkillRepositoryDTO {
  return {
    id: '512',
    repository: 'https://github.com/acme/skills',
    branch: 'main',
    accessToken: { configured: true },
    commitId: 'aaaaaaa1111111111111111111111111111111aa',
    version: '3',
    skills: [
      { id: SKILL_IDS.review, path: 'skills/review', name: 'review', description: 'Review code changes' },
      { id: SKILL_IDS.release, path: 'skills/release', name: 'release', description: 'Prepare a release' },
    ],
    createdAt: 0,
    updatedAt: 0,
    ...overrides,
  }
}
