import { useMemo } from 'react'
import { MAX_AGENT_SKILLS } from '@/features/catalog/ai-agent-draft-codec'
import type { CapabilityDirectory } from '@/features/catalog/CapabilitySelectionPanels'
import type { SkillRepositoryDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { StringTagInput } from '@/shared/ui/controls/StringTagInput'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'

/** 从技能库按顺序选择技能；库内名称唯一，因此标签显示名称，草稿只保存 ID。 */
export function AgentSkillInput({ id, value, onChange, repositories, directory, disabled, invalid, describedBy }: {
  id: string
  value: string[]
  onChange: (skillIds: string[]) => void
  repositories: readonly SkillRepositoryDTO[]
  directory?: CapabilityDirectory
  disabled: boolean
  invalid: boolean
  describedBy?: string
}) {
  const { t } = useI18n()
  const skills = useMemo(() => repositories
    .flatMap(repository => repository.skills)
    .sort((left, right) => left.name.localeCompare(right.name)), [repositories])
  const status = directory?.status ?? 'ready'
  // 目录未知时不展示裸 ID；草稿中的选择保持不变。
  if (status === 'loading') return <LoadingIndicator label={t('ai.catalog.form.skillsLoading')} />
  if (status === 'error') return <div className="inline-hint" role="alert">
    {t('ai.catalog.form.skillsLoadFailed')}{' '}
    <Button variant="secondary" size="compact" onClick={directory?.retry}>{t('shared.retry')}</Button>
  </div>

  const nameById = new Map(skills.map(skill => [skill.id, skill.name]))
  const labels = value.map(skillId => nameById.get(skillId) ?? `${skillId} · ${t('ai.catalog.form.unavailable')}`)
  const idByLabel = new Map([
    ...skills.map(skill => [skill.name, skill.id] as const),
    ...value.map((skillId, index) => [labels[index]!, skillId] as const),
  ])
  return <StringTagInput
    id={id}
    label={t('ai.catalog.form.agentSkills')}
    value={labels}
    onChange={next => onChange(next.flatMap(label => idByLabel.get(label) ?? []))}
    max={MAX_AGENT_SKILLS}
    candidates={skills}
    candidateEmptyText={t('ai.catalog.form.skillsNoCandidates')}
    candidateNoMatchText={t('ai.catalog.form.skillsNoMatches')}
    placeholder={t('ai.catalog.form.skillsPlaceholder')}
    disabled={disabled}
    invalid={invalid}
    describedBy={describedBy}
    reorderable
  />
}
