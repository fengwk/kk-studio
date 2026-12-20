import { useEffect, useId, useMemo, useRef, useState, type FormEvent } from 'react'
import { useI18n } from '@/shared/i18n'
import { includesSearch } from '@/shared/lib/search-utils'
import { presentConflict, type ConflictPresentation } from '@/shared/conflict/conflict-presenter'
import { Badge } from '@/shared/ui/data/Badge'
import { Mono } from '@/shared/ui/data/Mono'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { SearchField } from '@/shared/ui/controls/SearchField'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import {
  addEnvironmentSkills,
  discoverEnvironmentSkills,
  type SkillItem,
} from './local-resources'
import {
  environmentResourceErrorText,
  isUncertainWriteError,
  skillConflictStatus,
  skillStatusLabel,
  skillStatusTone,
} from './environment-resource-utils'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'
import './environment-resources.css'

interface SkillPreview {
  repository: string
  ref: string
  commit: string
  items: SkillItem[]
}

export interface EnvironmentSkillInstallDialogProps {
  environment: EnvironmentDTO
  existingSkills: readonly SkillItem[]
  onClose: () => void
  onChanged: () => void
}

/**
 * 安装流程：先预览固定提交，再选择候选并提交确认过的提交与名称。
 * 同名冲突逐项标明且不可选；写入结果未知或冲突时回读列表，不自动覆盖。
 */
export function EnvironmentSkillInstallDialog({
  environment,
  existingSkills,
  onClose,
  onChanged,
}: EnvironmentSkillInstallDialogProps) {
  const { t } = useI18n()
  const repositoryId = `skill-install-repository-${useId().replace(/[^a-zA-Z0-9_-]/g, '')}`
  const refId = `skill-install-ref-${useId().replace(/[^a-zA-Z0-9_-]/g, '')}`
  const repositoryErrorId = `${repositoryId}-error`
  const [repository, setRepository] = useState('')
  const [ref, setRef] = useState('')
  const [repositoryError, setRepositoryError] = useState<string | null>(null)
  const [previewing, setPreviewing] = useState(false)
  const [preview, setPreview] = useState<SkillPreview | null>(null)
  const [search, setSearch] = useState('')
  const [selected, setSelected] = useState<Set<string>>(() => new Set())
  const [installing, setInstalling] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [conflict, setConflict] = useState<ConflictPresentation | null>(null)
  const [uncertain, setUncertain] = useState(false)
  const [results, setResults] = useState<SkillItem[] | null>(null)
  const previewController = useRef<AbortController | null>(null)
  const installController = useRef<AbortController | null>(null)

  useEffect(() => () => {
    previewController.current?.abort()
    installController.current?.abort()
  }, [])

  const candidates = useMemo(() => {
    if (!preview) return []
    return preview.items
      .map((item) => ({
        item,
        conflictStatus: skillConflictStatus(item, existingSkills),
      }))
      .filter(({ item }) => (
        includesSearch(item.name, search)
        || includesSearch(item.description ?? '', search)
        || includesSearch(item.path ?? '', search)
      ))
  }, [preview, existingSkills, search])

  const selectableVisible = candidates
    .filter(({ conflictStatus }) => conflictStatus === null)
    .map(({ item }) => item.name)
  const allSelected = selectableVisible.length > 0
    && selectableVisible.every((name) => selected.has(name))
  const someSelected = selectableVisible.some((name) => selected.has(name))
  const selectedNames = preview
    ? preview.items
      .filter((item) => selected.has(item.name) && skillConflictStatus(item, existingSkills) === null)
      .map((item) => item.name)
    : []
  const canInstall = preview != null
    && preview.commit !== ''
    && selectedNames.length > 0
    && !previewing
    && !installing

  async function runPreview() {
    const trimmedRepository = repository.trim()
    const trimmedRef = ref.trim()
    if (trimmedRepository === '') {
      setRepositoryError(t('ai.environment.skills.install.repositoryRequired'))
      return
    }
    setRepositoryError(null)
    setError(null)
    setConflict(null)
    setUncertain(false)
    setResults(null)
    previewController.current?.abort()
    const controller = new AbortController()
    previewController.current = controller
    setPreviewing(true)
    try {
      const items = await discoverEnvironmentSkills(
        environment.id,
        {
          repository: trimmedRepository,
          ref: trimmedRef || undefined,
          patterns: ['*'],
        },
        controller.signal,
      )
      if (controller.signal.aborted) return
      const resolvedRepository = items.find((item) => item.repository)?.repository ?? trimmedRepository
      const resolvedRef = items.find((item) => item.ref)?.ref ?? trimmedRef
      const commit = items.find((item) => item.commit)?.commit ?? ''
      setPreview({ repository: resolvedRepository, ref: resolvedRef, commit, items })
      setSelected(new Set())
      setSearch('')
    } catch (failure) {
      if (controller.signal.aborted) return
      const presented = presentConflict(failure)
      if (presented) {
        setConflict(presented)
        onChanged()
      } else {
        setError(environmentResourceErrorText(failure, t))
      }
    } finally {
      if (previewController.current === controller) {
        previewController.current = null
        setPreviewing(false)
      }
    }
  }

  function submitPreview(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (previewing || installing) return
    void runPreview()
  }

  async function runInstall() {
    if (!preview || !preview.commit || selectedNames.length === 0) return
    setError(null)
    setConflict(null)
    setUncertain(false)
    installController.current?.abort()
    const controller = new AbortController()
    installController.current = controller
    setInstalling(true)
    try {
      const installed = await addEnvironmentSkills(
        environment.id,
        {
          repository: preview.repository,
          ref: preview.ref || undefined,
          commit: preview.commit,
          names: selectedNames,
        },
        controller.signal,
      )
      if (controller.signal.aborted) return
      setResults(installed)
      onChanged()
    } catch (failure) {
      if (controller.signal.aborted) return
      const presented = presentConflict(failure)
      if (presented) {
        setConflict(presented)
        onChanged()
      } else if (isUncertainWriteError(failure)) {
        setUncertain(true)
        onChanged()
      } else {
        setError(environmentResourceErrorText(failure, t))
      }
    } finally {
      if (installController.current === controller) {
        installController.current = null
        setInstalling(false)
      }
    }
  }

  function toggleSelectAll(checked: boolean) {
    setSelected((current) => {
      const next = new Set(current)
      for (const name of selectableVisible) {
        if (checked) next.add(name)
        else next.delete(name)
      }
      return next
    })
  }

  function toggleCandidate(name: string, checked: boolean) {
    setSelected((current) => {
      const next = new Set(current)
      if (checked) next.add(name)
      else next.delete(name)
      return next
    })
  }

  return (
    <Dialog
      className="env-skill-install-dialog modal-touch-target"
      title={t('ai.environment.skills.install.title', { name: environment.name })}
      pending={installing}
      onClose={onClose}
    >
      <form className="modal-card-form" noValidate onSubmit={submitPreview}>
        <div className="modal-body">
          {results !== null ? (
            <div className="env-skill-install-results">
              <h3 className="env-skill-install-subtitle">
                {t('ai.environment.skills.install.results')}
              </h3>
              <ul className="env-skill-result-list">
                {results.map((item) => (
                  <li key={item.name} className="env-skill-result-item">
                    <span className="env-skill-name">{item.name}</span>
                    <Badge tone={skillStatusTone(item.status)}>
                      {skillStatusLabel(item.status, t)}
                    </Badge>
                  </li>
                ))}
              </ul>
            </div>
          ) : (
            <>
              <div className="env-skill-install-source">
                <div className={`form-group${repositoryError ? ' is-error' : ''}`}>
                  <FieldLabel htmlFor={repositoryId} required>
                    {t('ai.environment.skills.install.repository')}
                  </FieldLabel>
                  <TextInput
                    id={repositoryId}
                    value={repository}
                    placeholder={t('ai.environment.skills.install.repositoryPlaceholder')}
                    invalid={repositoryError != null}
                    aria-describedby={repositoryError ? repositoryErrorId : undefined}
                    disabled={previewing || installing}
                    onChange={(event) => {
                      setRepository(event.target.value)
                      setRepositoryError(null)
                      setError(null)
                    }}
                  />
                  {repositoryError ? (
                    <FieldError id={repositoryErrorId} role="alert">
                      {repositoryError}
                    </FieldError>
                  ) : null}
                </div>
                <div className="form-group">
                  <FieldLabel htmlFor={refId}>
                    {t('ai.environment.skills.install.ref')}
                  </FieldLabel>
                  <TextInput
                    id={refId}
                    value={ref}
                    placeholder={t('ai.environment.skills.install.refPlaceholder')}
                    disabled={previewing || installing}
                    onChange={(event) => {
                      setRef(event.target.value)
                      setError(null)
                    }}
                  />
                </div>
                <Button
                  type="submit"
                  variant="secondary"
                  className="env-skill-install-preview"
                  loading={previewing}
                  disabled={installing}
                >
                  {t('ai.environment.skills.install.preview')}
                </Button>
              </div>

              {previewing ? (
                <LoadingIndicator label={t('ai.environment.skills.install.previewing')} />
              ) : null}

              {conflict ? (
                <div className="env-resource-conflict" role="alert">
                  <strong>{t('shared.conflict.title')}</strong>
                  <p>{t('shared.conflict.reason', { reason: conflict.reason })}</p>
                  <p>{conflict.detail}</p>
                  <div className="env-resource-conflict-actions">
                    <Button
                      size="compact"
                      variant="secondary"
                      disabled={previewing || installing}
                      onClick={() => void runPreview()}
                    >
                      {t('ai.environment.skills.install.repreview')}
                    </Button>
                  </div>
                </div>
              ) : null}

              {error ? (
                <p className="env-resource-error" role="alert">{error}</p>
              ) : null}

              {uncertain ? (
                <p className="env-resource-notice" role="status">
                  {t('ai.environment.skills.uncertain')}
                </p>
              ) : null}

              {preview ? (
                <>
                  <dl className="env-skill-install-summary">
                    <div className="env-skill-install-summary-item">
                      <dt className="env-skill-install-summary-label">
                        {t('ai.environment.skills.install.target')}
                      </dt>
                      <dd className="env-skill-install-summary-value">{environment.name}</dd>
                    </div>
                    <div className="env-skill-install-summary-item">
                      <dt className="env-skill-install-summary-label">
                        {t('ai.environment.skills.install.source')}
                      </dt>
                      <dd className="env-skill-install-summary-value">
                        <Mono>{preview.repository}</Mono>
                      </dd>
                    </div>
                    {preview.ref ? (
                      <div className="env-skill-install-summary-item">
                        <dt className="env-skill-install-summary-label">
                          {t('ai.environment.skills.install.refResolved')}
                        </dt>
                        <dd className="env-skill-install-summary-value">
                          <Mono>{preview.ref}</Mono>
                        </dd>
                      </div>
                    ) : null}
                    <div className="env-skill-install-summary-item">
                      <dt className="env-skill-install-summary-label">
                        {t('ai.environment.skills.install.commit')}
                      </dt>
                      <dd className="env-skill-install-summary-value">
                        {preview.commit
                          ? <Mono title={preview.commit}>{preview.commit}</Mono>
                          : '—'}
                      </dd>
                    </div>
                  </dl>

                  {preview.items.length === 0 ? (
                    <StateBlock title={t('ai.environment.skills.install.previewEmpty')} />
                  ) : (
                    <>
                      {!preview.commit ? (
                        <p className="env-resource-error" role="alert">
                          {t('ai.environment.skills.install.commitMissing')}
                        </p>
                      ) : null}
                      <div className="env-skill-candidate-toolbar">
                        <SearchField
                          value={search}
                          onChange={setSearch}
                          placeholder={t('ai.environment.skills.install.searchPlaceholder')}
                          aria-label={t('ai.environment.skills.install.searchLabel')}
                        />
                        <Checkbox
                          checked={allSelected}
                          indeterminate={someSelected && !allSelected}
                          disabled={selectableVisible.length === 0 || installing}
                          onChange={toggleSelectAll}
                          label={t('ai.environment.skills.install.selectAll')}
                        />
                        <span className="env-skill-selected-count" role="status">
                          {t('ai.environment.skills.install.selectedCount', {
                            count: selectedNames.length,
                          })}
                        </span>
                      </div>
                      {selectedNames.length > 0 ? (
                        <p className="env-skill-selected-names" role="status">
                          {t('ai.environment.skills.install.selectedNames', {
                            names: selectedNames.join(', '),
                          })}
                        </p>
                      ) : null}
                      {candidates.length === 0 ? (
                        <StateBlock title={t('shared.noSearchMatches')} />
                      ) : (
                        <ul className="env-skill-candidate-list">
                          {candidates.map(({ item, conflictStatus }) => (
                            <li key={item.name} className="env-skill-candidate">
                              <Checkbox
                                checked={conflictStatus === null && selected.has(item.name)}
                                disabled={conflictStatus !== null || installing}
                                onChange={(checked) => toggleCandidate(item.name, checked)}
                                label={(
                                  <span className="env-skill-candidate-content">
                                    <span className="env-skill-candidate-head">
                                      <span className="env-skill-candidate-name">{item.name}</span>
                                      {conflictStatus !== null ? (
                                        <>
                                          <Badge tone="warning">
                                            {t('ai.environment.skills.install.conflict')}
                                          </Badge>
                                          <Badge tone={skillStatusTone(conflictStatus)}>
                                            {skillStatusLabel(conflictStatus, t)}
                                          </Badge>
                                        </>
                                      ) : (
                                        <Badge tone={skillStatusTone(item.status)}>
                                          {skillStatusLabel(item.status, t)}
                                        </Badge>
                                      )}
                                    </span>
                                    {item.description ? (
                                      <span className="env-skill-candidate-desc">
                                        {item.description}
                                      </span>
                                    ) : null}
                                    {item.path ? (
                                      <span className="env-skill-candidate-path">
                                        <Mono>{item.path}</Mono>
                                      </span>
                                    ) : null}
                                  </span>
                                )}
                              />
                            </li>
                          ))}
                        </ul>
                      )}
                    </>
                  )}
                </>
              ) : null}
            </>
          )}
        </div>
        <div className="modal-footer">
          {results !== null ? (
            <Button onClick={onClose}>{t('ai.environment.skills.install.done')}</Button>
          ) : (
            <>
              <Button variant="secondary" onClick={onClose} disabled={installing}>
                {t('shared.cancel')}
              </Button>
              {preview && preview.items.length > 0 ? (
                <Button
                  onClick={() => void runInstall()}
                  loading={installing}
                  disabled={!canInstall}
                >
                  {t('ai.environment.skills.install.confirm', { count: selectedNames.length })}
                </Button>
              ) : null}
            </>
          )}
        </div>
      </form>
    </Dialog>
  )
}
