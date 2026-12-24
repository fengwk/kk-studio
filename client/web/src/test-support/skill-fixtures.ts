import type { SkillRepositoryDTO } from '@/shared/api/generated/contracts'

export const SKILL_IDS = {
  review: '00000000-0000-4000-8000-000000000201',
  release: '00000000-0000-4000-8000-000000000202',
  docs: '00000000-0000-4000-8000-000000000203',
} as const

export function testSkillRepository(overrides: Partial<SkillRepositoryDTO> = {}): SkillRepositoryDTO {
  return {
    id: '00000000-0000-4000-8000-000000000200',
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
