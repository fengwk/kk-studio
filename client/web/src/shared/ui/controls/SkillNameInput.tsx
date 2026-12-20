import { useI18n } from '@/shared/i18n'
import {
  MAX_AGENT_SKILLS,
  MAX_SKILL_NAME_CODE_POINTS,
  codePointLength,
  hasControlOrLinebreak,
} from '@/shared/lib/skill-name'
import {
  StringTagInput,
  type TagCandidate,
  type TagCandidateStatus,
} from './StringTagInput'

export interface SkillNameInputProps {
  id: string
  label: string
  value: string[]
  onChange: (next: string[]) => void
  candidates?: readonly TagCandidate[]
  candidateStatus?: TagCandidateStatus
  onCandidatesFocus?: () => void
  onRetryCandidates?: () => void
  invalid?: boolean
  disabled?: boolean
  describedBy?: string
  error?: string
  placeholder?: string
}

/** Ordered skill tags with exact names, newline paste splitting and candidate navigation. */
export function SkillNameInput({
  id,
  label,
  value,
  onChange,
  candidates,
  candidateStatus,
  onCandidatesFocus,
  onRetryCandidates,
  invalid = false,
  disabled = false,
  describedBy,
  error,
  placeholder,
}: SkillNameInputProps) {
  const { t } = useI18n()
  const validateEntry = (entry: string, previous: readonly string[]): string | undefined => {
    if (codePointLength(entry) > MAX_SKILL_NAME_CODE_POINTS) {
      return t('ai.catalog.validation.skillNameTooLong', { max: MAX_SKILL_NAME_CODE_POINTS })
    }
    if (hasControlOrLinebreak(entry)) {
      return t('ai.catalog.validation.skillNameControl')
    }
    if (previous.includes(entry)) {
      return t('ai.catalog.validation.skillNameDuplicate', { name: entry })
    }
    if (previous.length >= MAX_AGENT_SKILLS) {
      return t('ai.catalog.validation.skillsLimit', { max: MAX_AGENT_SKILLS })
    }
    return undefined
  }

  return (
    <StringTagInput
      id={id}
      label={label}
      value={value}
      onChange={onChange}
      placeholder={placeholder}
      invalid={invalid}
      disabled={disabled}
      describedBy={describedBy}
      validateEntry={validateEntry}
      error={error}
      candidates={candidates ?? []}
      candidateStatus={candidateStatus}
      onCandidatesFocus={onCandidatesFocus}
      onRetryCandidates={onRetryCandidates}
      candidateLoadingText={t('ai.catalog.form.skillsLoading')}
      candidatePartialFailureText={t('ai.catalog.form.skillsPartialFailed')}
      candidateFailureText={t('ai.catalog.form.skillsLoadFailed')}
      candidateEmptyText={t('ai.catalog.form.skillsNoCandidates')}
      candidateNoMatchText={t('ai.catalog.form.skillsNoMatches')}
      retryLabel={t('shared.retry')}
      pasteMode="newline"
      commitOnComma={false}
      reorderable
    />
  )
}
