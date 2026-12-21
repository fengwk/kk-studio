import { useEffect, useMemo, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { ChevronRight, MoreHorizontal } from 'lucide-react'
import { useI18n } from '@/shared/i18n'
import { includesSearch } from '@/shared/lib/search-utils'
import { presentConflict, type ConflictPresentation } from '@/shared/conflict/conflict-presenter'
import { ConflictPresenter } from '@/shared/conflict/ConflictPresenter'
import { Badge } from '@/shared/ui/data/Badge'
import { Mono } from '@/shared/ui/data/Mono'
import { Button } from '@/shared/ui/controls/Button'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { SearchField } from '@/shared/ui/controls/SearchField'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { Menu, type MenuItem } from '@/shared/ui/overlays/Menu'
import { EnvironmentSkillInstallDialog } from './EnvironmentSkillInstallDialog'
import {
  checkEnvironmentSkills,
  environmentResourceQueryKeys,
  listEnvironmentSkills,
  removeEnvironmentSkill,
  updateEnvironmentSkill,
  type SkillItem,
} from './local-resources'
import {
  environmentResourceErrorText,
  isManagedSkill,
  isUncertainWriteError,
  mergeSkillCheckResult,
  shortCommit,
  skillStatusLabel,
  skillStatusTone,
} from './environment-resource-utils'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'
import './environment-resources.css'

function SkillDetailValue({ value, mono = false }: { value?: string | null; mono?: boolean }) {
  if (!value) {
    return <dd className="env-skill-detail-value">—</dd>
  }
  return (
    <dd className="env-skill-detail-value">
      {mono ? <Mono>{value}</Mono> : value}
    </dd>
  )
}

interface SkillRowProps {
  item: SkillItem
  checking: boolean
  onCheck: (item: SkillItem) => void
  onUpdate: (item: SkillItem) => void
  onRemove: (item: SkillItem) => void
}

function SkillRow({ item, checking, onCheck, onUpdate, onRemove }: SkillRowProps) {
  const { t } = useI18n()
  const [expanded, setExpanded] = useState(false)
  const [menuAnchor, setMenuAnchor] = useState<HTMLButtonElement>()
  const menuHost = useRef<HTMLDivElement>(null)

  useEffect(() => {
    if (!menuAnchor) return
    const outside = (event: PointerEvent) => {
      if (event.target instanceof Node && !menuHost.current?.contains(event.target)) {
        setMenuAnchor(undefined)
      }
    }
    document.addEventListener('pointerdown', outside)
    return () => document.removeEventListener('pointerdown', outside)
  }, [menuAnchor])

  const managed = isManagedSkill(item)
  const canMutate = managed && Boolean(item.contentHash)
  const canUpdate = canMutate && item.status === 'update' && Boolean(item.targetCommit)
  const commit = shortCommit(item.commit)
  const menuItems: MenuItem[] = []
  if (managed) {
    menuItems.push({
      label: t('ai.environment.skills.action.check'),
      disabled: checking,
      onSelect: () => onCheck(item),
    })
    if (canUpdate) {
      menuItems.push({
        label: t('ai.environment.skills.action.update'),
        disabled: checking,
        onSelect: () => onUpdate(item),
      })
    }
    menuItems.push({
      label: t('ai.environment.skills.action.remove'),
      disabled: !canMutate || checking,
      onSelect: () => onRemove(item),
    })
  }

  return (
    <li className="env-skill-item">
      <div className="env-skill-summary">
        <button
          type="button"
          className="env-skill-toggle"
          aria-expanded={expanded}
          aria-label={t(
            expanded ? 'ai.environment.skills.collapse' : 'ai.environment.skills.expand',
            { name: item.name },
          )}
          onClick={() => setExpanded((current) => !current)}
        >
          <ChevronRight aria-hidden="true" />
        </button>
        <div className="env-skill-main">
          <div className="env-skill-title-row">
            <span className="env-skill-name">{item.name}</span>
            <Badge tone={skillStatusTone(item.status)}>
              {skillStatusLabel(item.status, t)}
            </Badge>
            {commit ? (
              <Mono className="env-skill-commit" title={item.commit ?? undefined}>{commit}</Mono>
            ) : null}
          </div>
          {item.description ? (
            <p className="env-skill-description" title={item.description}>
              {item.description}
            </p>
          ) : null}
        </div>
        {managed ? (
          <div className="env-skill-actions" ref={menuHost}>
            <IconButton
              label={t('ai.environment.skills.actions', { name: item.name })}
              size="compact"
              aria-haspopup="menu"
              aria-expanded={menuAnchor != null}
              disabled={checking}
              onClick={(event) => setMenuAnchor(menuAnchor ? undefined : event.currentTarget)}
            >
              <MoreHorizontal aria-hidden="true" />
            </IconButton>
            {menuAnchor ? (
              <Menu
                items={menuItems}
                returnFocusTo={menuAnchor}
                onClose={() => setMenuAnchor(undefined)}
              />
            ) : null}
          </div>
        ) : null}
      </div>
      {expanded ? (
        <dl className="env-skill-details">
          <div className="env-skill-detail-row">
            <dt className="env-skill-detail-label">
              {t('ai.environment.skills.detail.description')}
            </dt>
            <SkillDetailValue value={item.description} />
          </div>
          <div className="env-skill-detail-row">
            <dt className="env-skill-detail-label">
              {t('ai.environment.skills.detail.source')}
            </dt>
            <SkillDetailValue value={item.repository} mono />
          </div>
          <div className="env-skill-detail-row">
            <dt className="env-skill-detail-label">
              {t('ai.environment.skills.detail.path')}
            </dt>
            <SkillDetailValue value={item.path} mono />
          </div>
          <div className="env-skill-detail-row">
            <dt className="env-skill-detail-label">
              {t('ai.environment.skills.detail.ref')}
            </dt>
            <SkillDetailValue value={item.ref} mono />
          </div>
          <div className="env-skill-detail-row">
            <dt className="env-skill-detail-label">
              {t('ai.environment.skills.detail.commit')}
            </dt>
            <SkillDetailValue value={item.commit} mono />
          </div>
          {item.targetCommit ? (
            <div className="env-skill-detail-row">
              <dt className="env-skill-detail-label">
                {t('ai.environment.skills.detail.targetCommit')}
              </dt>
              <SkillDetailValue value={item.targetCommit} mono />
            </div>
          ) : null}
          <div className="env-skill-detail-row">
            <dt className="env-skill-detail-label">
              {t('ai.environment.skills.statusLabel')}
            </dt>
            <dd className="env-skill-detail-value">{skillStatusLabel(item.status, t)}</dd>
          </div>
        </dl>
      ) : null}
    </li>
  )
}

export interface EnvironmentSkillsSectionProps {
  environment: EnvironmentDTO
}

/** Environment 受管技能与本地技能的只读列表及显式管理操作。 */
export function EnvironmentSkillsSection({ environment }: EnvironmentSkillsSectionProps) {
  const { t } = useI18n()
  const queryClient = useQueryClient()
  const offline = environment.status === 'OFFLINE'
  const skillsQuery = useQuery({
    queryKey: environmentResourceQueryKeys.skills(environment.id),
    queryFn: ({ signal }) => listEnvironmentSkills(environment.id, signal),
    enabled: !offline,
  })
  const [search, setSearch] = useState('')
  const [installOpen, setInstallOpen] = useState(false)
  const [checkResults, setCheckResults] = useState<Record<string, SkillItem>>({})
  const [checkingName, setCheckingName] = useState<string | null>(null)
  const [updateTarget, setUpdateTarget] = useState<SkillItem | null>(null)
  const [removeTarget, setRemoveTarget] = useState<SkillItem | null>(null)
  const [updateError, setUpdateError] = useState<string | null>(null)
  const [removeError, setRemoveError] = useState<string | null>(null)
  const [updatePending, setUpdatePending] = useState(false)
  const [removePending, setRemovePending] = useState(false)
  const [conflict, setConflict] = useState<ConflictPresentation | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const [actionError, setActionError] = useState<string | null>(null)
  const checkController = useRef<AbortController | null>(null)
  const updateController = useRef<AbortController | null>(null)
  const removeController = useRef<AbortController | null>(null)

  useEffect(() => () => {
    checkController.current?.abort()
    updateController.current?.abort()
    removeController.current?.abort()
  }, [])

  const skills = useMemo(() => skillsQuery.data ?? [], [skillsQuery.data])
  const effectiveSkills = useMemo(
    () => skills.map((item) => mergeSkillCheckResult(item, checkResults[item.name])),
    [skills, checkResults],
  )
  const filteredSkills = useMemo(
    () => effectiveSkills.filter((item) => (
      includesSearch(item.name, search) || includesSearch(item.description ?? '', search)
    )),
    [effectiveSkills, search],
  )

  async function reloadSkills() {
    await queryClient.invalidateQueries({
      queryKey: environmentResourceQueryKeys.skills(environment.id),
    })
  }

  async function handleCheck(item: SkillItem) {
    setNotice(null)
    setActionError(null)
    setConflict(null)
    checkController.current?.abort()
    const controller = new AbortController()
    checkController.current = controller
    setCheckingName(item.name)
    try {
      const results = await checkEnvironmentSkills(
        environment.id,
        { names: [item.name] },
        controller.signal,
      )
      if (controller.signal.aborted) return
      setCheckResults((current) => {
        const next = { ...current }
        for (const result of results) {
          next[result.name] = result
        }
        return next
      })
    } catch (failure) {
      if (controller.signal.aborted) return
      const presented = presentConflict(failure)
      if (presented) {
        setConflict(presented)
        void reloadSkills()
      } else {
        setActionError(environmentResourceErrorText(failure, t))
      }
    } finally {
      if (checkController.current === controller) {
        checkController.current = null
        setCheckingName(null)
      }
    }
  }

  function openUpdate(item: SkillItem) {
    if (!item.targetCommit || !item.contentHash) return
    setUpdateError(null)
    setUpdateTarget(item)
  }

  async function handleUpdate() {
    const target = updateTarget
    if (!target || !target.targetCommit || !target.contentHash) return
    setUpdateError(null)
    updateController.current?.abort()
    const controller = new AbortController()
    updateController.current = controller
    setUpdatePending(true)
    try {
      await updateEnvironmentSkill(
        environment.id,
        {
          name: target.name,
          commit: target.targetCommit,
          contentHash: target.contentHash,
        },
        controller.signal,
      )
      if (controller.signal.aborted) return
      setUpdateTarget(null)
      setCheckResults((current) => {
        const next = { ...current }
        delete next[target.name]
        return next
      })
      setNotice(t('ai.environment.skills.updated', { name: target.name }))
      await reloadSkills()
    } catch (failure) {
      if (controller.signal.aborted) return
      const presented = presentConflict(failure)
      if (presented) {
        setUpdateTarget(null)
        setConflict(presented)
        setCheckResults((current) => {
          const next = { ...current }
          delete next[target.name]
          return next
        })
        void reloadSkills()
      } else if (isUncertainWriteError(failure)) {
        setUpdateTarget(null)
        setNotice(t('ai.environment.skills.uncertain'))
        void reloadSkills()
      } else {
        setUpdateError(environmentResourceErrorText(failure, t))
      }
    } finally {
      if (updateController.current === controller) {
        updateController.current = null
        setUpdatePending(false)
      }
    }
  }

  async function handleRemove() {
    const target = removeTarget
    if (!target || !target.contentHash) return
    setRemoveError(null)
    removeController.current?.abort()
    const controller = new AbortController()
    removeController.current = controller
    setRemovePending(true)
    try {
      await removeEnvironmentSkill(
        environment.id,
        { name: target.name, contentHash: target.contentHash },
        controller.signal,
      )
      if (controller.signal.aborted) return
      setRemoveTarget(null)
      setCheckResults((current) => {
        const next = { ...current }
        delete next[target.name]
        return next
      })
      setNotice(t('ai.environment.skills.removed', { name: target.name }))
      await reloadSkills()
    } catch (failure) {
      if (controller.signal.aborted) return
      const presented = presentConflict(failure)
      if (presented) {
        setRemoveTarget(null)
        setConflict(presented)
        setCheckResults((current) => {
          const next = { ...current }
          delete next[target.name]
          return next
        })
        void reloadSkills()
      } else if (isUncertainWriteError(failure)) {
        setRemoveTarget(null)
        setNotice(t('ai.environment.skills.uncertain'))
        void reloadSkills()
      } else {
        setRemoveError(environmentResourceErrorText(failure, t))
      }
    } finally {
      if (removeController.current === controller) {
        removeController.current = null
        setRemovePending(false)
      }
    }
  }

  function handleInstallChanged() {
    setCheckResults({})
    void reloadSkills()
  }

  return (
    <section className="env-mgmt-section" aria-label={t('ai.environment.skills.title')}>
      <div className="env-mgmt-section-header">
        <h3 className="env-mgmt-section-title">{t('ai.environment.skills.title')}</h3>
      </div>
      <div className="env-resource-toolbar">
        <SearchField
          value={search}
          onChange={setSearch}
          placeholder={t('ai.environment.skills.searchPlaceholder')}
          aria-label={t('ai.environment.skills.searchLabel')}
        />
        <Button
          size="compact"
          disabled={offline || skillsQuery.isPending || skillsQuery.isError}
          onClick={() => {
            setNotice(null)
            setActionError(null)
            setInstallOpen(true)
          }}
        >
          {t('ai.environment.skills.install')}
        </Button>
      </div>
      {offline ? (
        <StateBlock title={t('ai.environment.skills.offline')} />
      ) : skillsQuery.isPending ? (
        <LoadingIndicator label={t('ai.environment.skills.loading')} />
      ) : skillsQuery.isError ? (
        <div className="env-events-failure">
          <StateBlock tone="danger" title={t('ai.environment.skills.loadFailed')} />
          <Button
            size="compact"
            variant="secondary"
            disabled={skillsQuery.isFetching}
            onClick={() => void skillsQuery.refetch({ cancelRefetch: false })}
          >
            {t('shared.retry')}
          </Button>
        </div>
      ) : skills.length === 0 ? (
        <StateBlock title={t('ai.environment.skills.empty')} />
      ) : filteredSkills.length === 0 ? (
        <StateBlock title={t('ai.environment.skills.noMatch')} />
      ) : (
        <ul className="env-skill-list" aria-label={t('ai.environment.skills.listLabel')}>
          {filteredSkills.map((item) => (
            <SkillRow
              key={item.name}
              item={item}
              checking={checkingName === item.name}
              onCheck={(target) => void handleCheck(target)}
              onUpdate={openUpdate}
              onRemove={(target) => {
                setRemoveError(null)
                setRemoveTarget(target)
              }}
            />
          ))}
        </ul>
      )}
      {notice ? <p className="env-resource-notice" role="status">{notice}</p> : null}
      {actionError ? <p className="env-resource-error" role="alert">{actionError}</p> : null}
      {installOpen ? (
        <EnvironmentSkillInstallDialog
          environment={environment}
          existingSkills={skills}
          onClose={() => setInstallOpen(false)}
          onChanged={handleInstallChanged}
        />
      ) : null}
      {updateTarget ? (
        <ConfirmActionModal
          className="modal-touch-target"
          modal={{
            title: t('ai.environment.skills.update.title', { name: updateTarget.name }),
            description: t('ai.environment.skills.update.description', {
              name: updateTarget.name,
              currentCommit: updateTarget.commit ?? '—',
              targetCommit: updateTarget.targetCommit ?? '—',
            }),
            confirmLabel: t('ai.environment.skills.update.confirm'),
            icon: 'refresh',
            error: updateError,
            onConfirm: () => void handleUpdate(),
          }}
          pending={updatePending}
          onClose={() => {
            if (!updatePending) {
              setUpdateTarget(null)
              setUpdateError(null)
            }
          }}
        />
      ) : null}
      {removeTarget ? (
        <ConfirmActionModal
          className="modal-touch-target"
          modal={{
            title: t('ai.environment.skills.remove.title', { name: removeTarget.name }),
            description: t('ai.environment.skills.remove.description', {
              name: removeTarget.name,
              environment: environment.name,
            }),
            confirmLabel: t('ai.environment.skills.remove.confirm'),
            icon: 'delete',
            tone: 'danger',
            error: removeError,
            onConfirm: () => void handleRemove(),
          }}
          pending={removePending}
          onClose={() => {
            if (!removePending) {
              setRemoveTarget(null)
              setRemoveError(null)
            }
          }}
        />
      ) : null}
      <ConflictPresenter
        conflict={conflict}
        onRefresh={() => {
          setConflict(null)
          setCheckResults({})
          void reloadSkills()
        }}
        onClose={() => setConflict(null)}
      />
    </section>
  )
}
