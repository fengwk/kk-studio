import { useEffect, useEffectEvent, useId, useRef, useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { skillPackageService } from '@/shared/api/skill-package-service'
import type { SecretUpdate, SkillPackageDTO, SkillPackagePreviewDTO, SkillPackagePreviewRequestDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { validSecretValue } from '@/shared/lib/config-validation'
import { queryKeys } from '@/shared/lib/query-keys'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { TextArea } from '@/shared/ui/controls/TextArea'
import { Badge } from '@/shared/ui/data/Badge'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { useUnsavedChangesConfirmation } from '@/shared/ui/overlays/useUnsavedChangesConfirmation'
import { isStalePreviewError, skillErrorMessage } from './skill-library-errors'
import './skills.css'

interface Variable {
  key: string
  value: string
  stored: boolean
  clear: boolean
}

function envPatch(rows: Variable[]): Record<string, SecretUpdate> | null {
  if (rows.filter(row => !row.clear).length > 128) return null
  const patch: Record<string, SecretUpdate> = Object.create(null)
  for (const { key, value, stored, clear } of rows) {
    if (!/^[A-Za-z_][A-Za-z0-9_]{0,127}$/.test(key) || key in patch ||
        (!stored && !value) || (value && (value.includes('\0') || !validSecretValue(value)))) return null
    patch[key] = clear ? { operation: 'CLEAR' } : value ? { operation: 'SET', value } : { operation: 'KEEP' }
  }
  return patch
}

/** 令牌和变量值仅存于编辑器，不进入查询或 mutation 缓存。 */
export function SkillPackageDialog({ repository, title, autoPreview = false, onClose }: {
  repository?: SkillPackageDTO
  title: string
  autoPreview?: boolean
  onClose: () => void
}) {
  const { t } = useI18n()
  const client = useQueryClient()
  const id = useId()
  const initialPatterns = repository?.includePatterns.join('\n') ?? '*'
  const [patterns, setPatterns] = useState(initialPatterns)
  const [name, setName] = useState(repository?.name ?? '')
  const [description, setDescription] = useState(repository?.description ?? '')
  const [address, setAddress] = useState(repository?.repository ?? '')
  const [branch, setBranch] = useState(repository?.branch ?? '')
  const [token, setToken] = useState('')
  const [clearToken, setClearToken] = useState(false)
  const [rows, setRows] = useState<Variable[]>(() => repository?.envKeys.map(key => ({ key, value: '', stored: true, clear: false })) ?? [])
  const [preview, setPreview] = useState<SkillPackagePreviewDTO | null>(null)
  const [pending, setPending] = useState<'preview' | 'save' | null>(null)
  const [error, setError] = useState<string | null>(null)
  const previewRequest = useRef<AbortController | null>(null)
  const feedback = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (preview || error || pending === 'preview') feedback.current?.scrollIntoView?.({ block: 'center' })
  }, [preview, error, pending])
  const busy = pending !== null
  const selected = preview?.skills.some(skill => skill.selected)
  const dirty = name !== (repository?.name ?? '') || description !== (repository?.description ?? '')
    || address !== (repository?.repository ?? '') || branch !== (repository?.branch ?? '') || Boolean(token) || clearToken
    || patterns !== initialPatterns || rows.some(row => !row.stored || row.value || row.clear)
  const { requestClose, confirmation } = useUnsavedChangesConfirmation(dirty, pending === 'save', onClose)

  function source(): SkillPackagePreviewRequestDTO {
    const rules = patterns.split('\n').map(rule => rule.trim()).filter(Boolean)
    return {
      ...(repository ? { packageId: repository.id } : { repository: address.trim() }),
      branch: branch.trim() || null,
      includePatterns: rules.length ? rules : ['*'],
      accessToken: token.trim() ? { operation: 'SET', value: token.trim() }
        : repository ? { operation: clearToken ? 'CLEAR' : 'KEEP' } : null,
    }
  }

  function changeSource(apply: () => void) {
    apply()
    setPreview(null)
    setError(null)
  }

  function changeRow(index: number, patch: Partial<Variable>) {
    setRows(rows.map((row, i) => i === index ? { ...row, ...patch } : row))
  }

  async function loadPreview() {
    if (!address.trim()) {
      setError(t('skills.error.addressRequired'))
      return
    }
    previewRequest.current?.abort()
    const controller = new AbortController()
    previewRequest.current = controller
    setPending('preview')
    setPreview(null)
    setError(null)
    try {
      const next = await skillPackageService.preview(source(), controller.signal)
      if (controller.signal.aborted) return
      if (repository && next.version !== repository.version) {
        setError(t('skills.error.version'))
        void client.invalidateQueries({ queryKey: queryKeys.skillPackages.list })
      } else setPreview(next)
    } catch (failure) {
      if (controller.signal.aborted) return
      setError(skillErrorMessage(failure, 'ai.common.resourceLoadFailed'))
    }
    setPending(null)
  }

  const previewOnOpen = useEffectEvent(() => { if (autoPreview) void loadPreview() })
  useEffect(() => {
    previewOnOpen()
    return () => previewRequest.current?.abort()
  }, [])

  async function save() {
    if (!preview) return
    const env = envPatch(rows)
    if (!env) {
      setError(t('skills.error.env'))
      return
    }
    setPending('save')
    setError(null)
    try {
      await skillPackageService.save({
        ...source(), name: name.trim(), description, env,
        branch: preview.branch, commitId: preview.commitId, includePatterns: preview.includePatterns,
        ...(repository && { expectedVersion: repository.version }),
      })
      onClose()
    } catch (failure) {
      setError(skillErrorMessage(failure, 'ai.catalog.validation.saveForm'))
      if (isStalePreviewError(failure)) setPreview(null)
      setPending(null)
    } finally {
      void client.invalidateQueries({ queryKey: queryKeys.skillPackages.list })
    }
  }

  return <>
    <Dialog className="skill-package-dialog modal-touch-target" title={title} pending={pending === 'save'} onClose={requestClose}>
      <div className="modal-body">
        <div className="skill-source-form">
          <div className="skill-source-fields">
            <div className="form-group">
              <FieldLabel required htmlFor={`${id}-name`}>{t('skills.name')}</FieldLabel>
              <TextInput id={`${id}-name`} value={name} disabled={busy} onChange={event => setName(event.target.value)} />
            </div>
            <div className="form-group">
              <FieldLabel htmlFor={`${id}-description`}>{t('skills.description')}</FieldLabel>
              <TextArea id={`${id}-description`} rows={2} maxLength={4096} value={description} disabled={busy} onChange={event => setDescription(event.target.value)} />
            </div>
            <div className="form-group">
              <FieldLabel required htmlFor={`${id}-address`}>{t('skills.repository')}</FieldLabel>
              <TextInput id={`${id}-address`} value={address} readOnly={Boolean(repository)} disabled={busy}
                placeholder="https://github.com/owner/repo" autoComplete="off"
                onChange={event => changeSource(() => setAddress(event.target.value))} />
            </div>
            <div className="form-group">
              <FieldLabel htmlFor={`${id}-branch`}>{t('skills.branch')}</FieldLabel>
              <TextInput id={`${id}-branch`} value={branch} disabled={busy} autoComplete="off"
                placeholder={repository?.branch ?? t('skills.branchPlaceholder')}
                onChange={event => changeSource(() => setBranch(event.target.value))} />
            </div>
            <div className="form-group">
              <FieldLabel htmlFor={`${id}-token`}>{t('skills.token')}</FieldLabel>
              <TextInput id={`${id}-token`} type="password" value={token} disabled={busy || clearToken} autoComplete="new-password"
                placeholder={t(repository?.accessToken.configured ? 'skills.tokenKeep' : 'skills.tokenOptional')}
                onChange={event => changeSource(() => setToken(event.target.value))} />
              {repository?.accessToken.configured && <Checkbox checked={clearToken} disabled={busy} label={t('skills.tokenClear')}
                onChange={checked => changeSource(() => { setClearToken(checked); setToken('') })} />}
            </div>
          </div>
          <div className="form-group">
            <FieldLabel htmlFor={`${id}-patterns`}>{t('skills.patterns')}</FieldLabel>
            <TextArea id={`${id}-patterns`} rows={2} value={patterns} placeholder="*" disabled={busy}
              onChange={event => changeSource(() => setPatterns(event.target.value))} />
            <span className="inline-hint">{t('skills.patternHint')}</span>
          </div>
          {rows.map((row, index) => <div className="skill-variable" key={index}>
            {row.stored ? <Checkbox label={t('skills.clearEnv', { name: row.key })} checked={row.clear} disabled={busy}
              onChange={clear => changeRow(index, { clear, value: '' })} />
              : <TextInput aria-label={t('skills.envKey')} placeholder={t('skills.envKey')} value={row.key} disabled={busy}
                onChange={event => changeRow(index, { key: event.target.value })} />}
            <TextInput type="password" autoComplete="new-password" value={row.value} disabled={busy || row.clear}
              aria-label={row.stored ? row.key : t('skills.envValue')} placeholder={t(row.stored ? 'skills.tokenKeep' : 'skills.envValue')}
              onChange={event => changeRow(index, { value: event.target.value })} />
            {!row.stored && <Button variant="secondary" disabled={busy} onClick={() => setRows(rows.filter((_, i) => i !== index))}>{t('skills.delete')}</Button>}
          </div>)}
          <Button variant="secondary" disabled={busy} onClick={() => setRows([...rows, { key: '', value: '', stored: false, clear: false }])}>{t('skills.addEnv')}</Button>
          {repository && <span className="skill-preview-revision">{t('skills.commit')}: {repository.commitId}</span>}
          <Button variant="secondary" disabled={busy} onClick={() => void loadPreview()}>{t('skills.preview')}</Button>
        </div>
        <div ref={feedback} className="skill-preview">
          {error && <FieldError role="alert">{error}</FieldError>}
          {pending === 'preview' && <LoadingIndicator label={t('skills.previewing')} />}
        </div>
        {preview && <section className="skill-preview" aria-label={t('skills.skills')}>
          <div className="skill-preview-header">
            <span className="skill-preview-revision">{preview.branch} · {preview.commitId}</span>
            {preview.commitId === repository?.commitId && <Badge>{t('skills.upToDate')}</Badge>}
          </div>
          {!selected && <p role="status">{t(preview.skills.length ? 'skills.selectOne' : 'skills.previewEmpty')}</p>}
          <ul className="skill-preview-list">
            {preview.skills.map(skill => <li className="skill-choice" key={skill.path}>
              <span className="skill-choice-name"><strong>{skill.name}</strong>
                <Badge tone={skill.selected ? 'info' : 'neutral'}>{t(skill.selected ? 'skills.selected' : 'skills.excluded')}</Badge>
              </span>
              <span className="skill-choice-detail">{skill.path}</span>
              <span className="skill-choice-detail">{skill.description}</span>
            </li>)}
          </ul>
        </section>}
      </div>
      <div className="modal-footer">
        <Button variant="secondary" disabled={pending === 'save'} onClick={requestClose}>{t('shared.cancel')}</Button>
        <Button loading={pending === 'save'} disabled={busy || !selected || !name.trim() || (!dirty && preview?.commitId === repository?.commitId)}
          onClick={() => void save()}>{t('skills.save')}</Button>
      </div>
    </Dialog>
    {confirmation}
  </>
}
