import { useEffect, useEffectEvent, useId, useRef, useState, type FormEvent } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import {
  confirmSkillRemovals,
  requiredSkillRemovals,
  skillLibraryService,
} from '@/shared/api/skill-library-service'
import type {
  SecretUpdate,
  SkillChange,
  SkillRemovalDTO,
  SkillRepositoryDTO,
  SkillRepositoryPreviewDTO,
  SkillRepositoryPreviewRequestDTO,
} from '@/shared/api/generated/contracts'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Badge, type BadgeTone } from '@/shared/ui/data/Badge'
import { Mono } from '@/shared/ui/data/Mono'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { useUnsavedChangesConfirmation } from '@/shared/ui/overlays/useUnsavedChangesConfirmation'
import { isStalePreviewError, skillErrorMessage } from './skill-library-errors'
import { SkillRemovalDialog } from './SkillRemovalDialog'
import './skills.css'

const CHANGE_BADGES: Record<Exclude<SkillChange, 'UNCHANGED'>, { tone: BadgeTone; label: TranslationKey }> = {
  AVAILABLE: { tone: 'neutral', label: 'skills.change.AVAILABLE' },
  CHANGED: { tone: 'info', label: 'skills.change.CHANGED' },
  REMOVED: { tone: 'warning', label: 'skills.change.REMOVED' },
}

/**
 * 添加或更新一个仓库：先预览固定提交，再保存完整选择。
 * 访问令牌只存在于本组件状态，不进入查询或 mutation 缓存，关闭即丢弃。
 */
export function SkillRepositoryDialog({ repository, title, autoPreview = false, onClose }: {
  repository?: SkillRepositoryDTO
  title: string
  autoPreview?: boolean
  onClose: () => void
}) {
  const { t } = useI18n()
  const client = useQueryClient()
  const id = useId()
  const [address, setAddress] = useState(repository?.repository ?? '')
  const [branch, setBranch] = useState(repository?.branch ?? '')
  const [token, setToken] = useState('')
  const [clearToken, setClearToken] = useState(false)
  const [preview, setPreview] = useState<SkillRepositoryPreviewDTO | null>(null)
  const [selected, setSelected] = useState<ReadonlySet<string>>(new Set())
  const [pending, setPending] = useState<'preview' | 'save' | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [removal, setRemoval] = useState<{ items: SkillRemovalDTO[]; changed: boolean } | null>(null)
  const previewRequest = useRef<AbortController | null>(null)

  const accessToken: SecretUpdate | null = token.trim()
    ? { operation: 'SET', value: token.trim() }
    : repository ? { operation: clearToken ? 'CLEAR' : 'KEEP' } : null
  const skills = preview?.skills ?? []
  const selectable = skills.filter(skill => skill.change !== 'REMOVED')
  const removals = skills
    .filter(skill => skill.skillId && !selected.has(skill.path))
    .map(skill => ({ skillId: skill.skillId!, name: skill.name, agents: skill.agents }))
  const sourceChanged = repository
    ? branch.trim() !== repository.branch || accessToken?.operation !== 'KEEP'
    : Boolean(address.trim() || branch.trim() || token)
  const selectionChanged = removals.length > 0 || selectable.some(skill => !skill.skillId && selected.has(skill.path))
  const updatable = sourceChanged || selectionChanged || (preview !== null && preview.commitId !== repository?.commitId)
  const { requestClose, confirmation } = useUnsavedChangesConfirmation(sourceChanged || selectionChanged, pending === 'save', onClose)

  function source(): SkillRepositoryPreviewRequestDTO {
    return {
      ...(repository ? { repositoryId: repository.id } : { repository: address.trim() }),
      branch: branch.trim() || null,
      accessToken,
    }
  }

  function changeSource(apply: () => void) {
    apply()
    setPreview(null)
    setError(null)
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
      const next = await skillLibraryService.preview(source(), controller.signal)
      if (controller.signal.aborted) return
      const available = next.skills.filter(skill => skill.change !== 'REMOVED')
      setPreview(next)
      setSelected(new Set(available
        .filter(skill => repository ? skill.skillId : selected.has(skill.path))
        .map(skill => skill.path)))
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

  async function save(confirmed: SkillRemovalDTO[]) {
    if (!preview) return
    setPending('save')
    setError(null)
    try {
      await skillLibraryService.save({
        ...source(),
        branch: preview.branch,
        commitId: preview.commitId,
        expectedVersion: preview.version ?? null,
        selectedPaths: selectable.filter(skill => selected.has(skill.path)).map(skill => skill.path),
        confirmedRemovals: confirmSkillRemovals(confirmed),
      })
      onClose()
    } catch (failure) {
      const latest = requiredSkillRemovals(failure)
      setRemoval(latest && { items: latest, changed: true })
      if (!latest) {
        setError(skillErrorMessage(failure, 'ai.catalog.validation.saveForm'))
        if (isStalePreviewError(failure)) setPreview(null)
      }
      setPending(null)
    } finally {
      // 失败响应也可能已经写入，列表始终以服务端为准。
      void client.invalidateQueries({ queryKey: queryKeys.skillRepositories.list })
      void client.invalidateQueries({ queryKey: queryKeys.agents.list })
    }
  }

  function toggle(path: string, checked: boolean) {
    const next = new Set(selected)
    if (checked) next.add(path)
    else next.delete(path)
    setSelected(next)
  }

  const busy = pending !== null
  return <>
    <Dialog className="skill-repository-dialog modal-touch-target" title={title} pending={pending === 'save'} onClose={requestClose}>
      <div className="modal-body">
        <form className="skill-source-form" noValidate onSubmit={(event: FormEvent) => {
          event.preventDefault()
          if (!busy) void loadPreview()
        }}>
          <div className="skill-source-fields">
            <div className="form-group">
              <FieldLabel required htmlFor={`${id}-address`}>{t('skills.repository')}</FieldLabel>
              <TextInput id={`${id}-address`} type="url" value={address} readOnly={Boolean(repository)} disabled={busy}
                placeholder="https://github.com/owner/repo" autoComplete="off"
                onChange={event => changeSource(() => setAddress(event.target.value))} />
            </div>
            <div className="form-group">
              <FieldLabel htmlFor={`${id}-branch`}>{t('skills.branch')}</FieldLabel>
              <TextInput id={`${id}-branch`} value={branch} disabled={busy} autoComplete="off"
                placeholder={t('skills.branchPlaceholder')}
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
          <Button type="submit" variant="secondary" disabled={busy}>{t('skills.preview')}</Button>
        </form>
        {error && <FieldError role="alert">{error}</FieldError>}
        {pending === 'preview' && <LoadingIndicator label={t('skills.previewing')} />}
        {preview && <section className="skill-preview" aria-label={t('skills.skills')}>
          <div className="skill-preview-header">
            {selectable.length > 0 && <Checkbox
              checked={selectable.every(skill => selected.has(skill.path))}
              indeterminate={selected.size > 0}
              disabled={busy}
              label={t('skills.selectAll')}
              onChange={checked => setSelected(new Set(checked ? selectable.map(skill => skill.path) : []))}
            />}
            <span className="skill-preview-revision">
              {preview.branch} · <Mono title={preview.commitId}>{preview.commitId.slice(0, 7)}</Mono>
              {repository && !updatable && <> · <span role="status">{t('skills.upToDate')}</span></>}
            </span>
          </div>
          {skills.length === 0 && <StateBlock title={t('skills.previewEmpty')} />}
          <ul className="skill-preview-list">
            {skills.map(skill => <li key={skill.path}>
              <Checkbox checked={selected.has(skill.path)} disabled={busy || skill.change === 'REMOVED'} aria-label={skill.name}
                onChange={checked => toggle(skill.path, checked)}>
                <span className="skill-choice">
                  <span className="skill-choice-name">
                    {skill.name}
                    {repository && skill.change !== 'UNCHANGED'
                      && <Badge tone={CHANGE_BADGES[skill.change].tone}>{t(CHANGE_BADGES[skill.change].label)}</Badge>}
                  </span>
                  <span className="skill-choice-detail">{skill.description}</span>
                </span>
              </Checkbox>
            </li>)}
          </ul>
          {repository && selected.size === 0 && <p className="inline-hint" role="status">{t('skills.selectOne')}</p>}
        </section>}
      </div>
      <div className="modal-footer">
        <Button variant="secondary" disabled={pending === 'save'} onClick={requestClose}>{t('shared.cancel')}</Button>
        <Button loading={pending === 'save'} disabled={busy || !preview || selected.size === 0 || !updatable}
          onClick={() => {
            if (removals.length > 0) setRemoval({ items: removals, changed: false })
            else void save([])
          }}>
          {t(repository ? 'skills.update' : 'skills.add')}
        </Button>
      </div>
    </Dialog>
    {removal && <SkillRemovalDialog title={t('skills.removal.title')} removals={removal.items}
      notice={removal.changed ? t('skills.removal.changed') : null} pending={pending === 'save'}
      onConfirm={() => void save(removal.items)} onClose={() => setRemoval(null)} />}
    {confirmation}
  </>
}
