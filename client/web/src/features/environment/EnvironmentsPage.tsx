import { useCallback, useDeferredValue, useState } from 'react'
import { SharingDialog } from '@/platform/DirectSharing'
import { Badge } from '@/shared/ui/data/Badge'
import { useQueries, useQuery, useQueryClient } from '@tanstack/react-query'
import { Box, CircleAlert, Download, Pencil, Plus, SlidersHorizontal, Trash2 } from 'lucide-react'
import {
  ENVIRONMENT_STATUS_LABEL_KEY,
  isEnvironmentRuntimeUnavailableError,
  filterEnvironments,
  presentEnvironmentConfig,
  presentUpdateProgress,
} from '@/features/environment/environment-utils'
import { EnvironmentInstallModal } from '@/features/environment/EnvironmentInstallModal'
import { EnvironmentConfigModal } from '@/features/environment/EnvironmentConfigModal'
import { EnvironmentConfigStatusBadge } from '@/features/environment/EnvironmentConfigStatusBadge'
import { EnvironmentManagementModal } from '@/features/environment/EnvironmentManagementModal'
import { environmentRuntimeQueryOptions, ownEnvironmentsQuery } from '@/features/environment/environment-queries'
import { PageHeading } from '@/shared/ui/layout/PageHeading'
import '@/shared/ui/cards/resource-page.css'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { SearchField } from '@/shared/ui/controls/SearchField'
import { Button } from '@/shared/ui/controls/Button'
import { ResourceCardSkeleton } from '@/shared/ui/cards/ResourceCardSkeleton'
import { ResourceCard, type ResourceCardMetaRow } from '@/shared/ui/cards/ResourceCard'
import { ResourceGrid } from '@/shared/ui/cards/ResourceGrid'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import { ConflictPresenter } from '@/shared/conflict/ConflictPresenter'
import { queryKeys } from '@/shared/lib/query-keys'
import { useI18n, type InterpolationValues, type TranslationKey } from '@/shared/i18n'
import { useEnvironmentCardActions } from '@/features/environment/useEnvironmentCardActions'
import { displayedEnvironmentCapabilities, environmentCapabilityState } from '@/features/environment/environment-capabilities'
import {
  environmentCapabilityLabel,
  environmentCapabilityNameLabel,
  environmentCapabilityStateLabel,
} from '@/shared/i18n/catalogs/environmentCapabilities'
import { useEnvironmentStatusRecheck } from '@/features/environment/useEnvironmentStatusRecheck'
import './environment-page.css'
import type {
  EnvironmentDTO,
  EnvironmentStatus,
  EnvironmentUpdateProgressDTO,
} from '@/shared/api/generated/contracts'

type Translate = (key: TranslationKey, values?: InterpolationValues) => string

type EditorState =
  | { mode: 'create' }
  | { mode: 'edit'; environment: EnvironmentDTO }

function formatUpdateProgress(update: EnvironmentUpdateProgressDTO, t: Translate): string {
  const progress = presentUpdateProgress(update)
  if (progress.percent == null || progress.total == null) {
    return t('ai.environment.update.progressUnknownTotal', {
      targetVersion: update.targetVersion,
      downloaded: progress.downloaded,
    })
  }
  return t('ai.environment.update.progressKnownTotal', {
    targetVersion: update.targetVersion,
    downloaded: progress.downloaded,
    total: progress.total,
    percent: progress.percent,
  })
}

function connectionBadgeTone(
  status: EnvironmentStatus,
): 'success' | 'info' | 'warning' {
  if (status === 'READY') return 'success'
  if (status === 'CONNECTING') return 'info'
  return 'warning'
}

export function EnvironmentsPage() {
  const { t, locale } = useI18n()
  const queryClient = useQueryClient()

  const [sharing, setSharing] = useState<EnvironmentDTO>()
  const [editor, setEditor] = useState<EditorState | null>(null)
  const [installTarget, setInstallTarget] = useState<EnvironmentDTO | null>(null)
  const [uninstallTarget, setUninstallTarget] = useState<EnvironmentDTO | null>(null)

  const [manageId, setManageId] = useState<string | null>(null)
  const [search, setSearch] = useState('')
  // 输入保持即时响应，过滤按延迟值进行，避免每个按键都重排卡片。
  const deferredSearch = useDeferredValue(search)

  const {
    deleteTarget,
    setDeleteTarget,
    deleteError,
    setDeleteError,
    updateTarget,
    setUpdateTarget,
    updateError,
    setUpdateError,
    conflict,
    setConflict,
    clearAllTargets,
    updateMutation,
    updateReceipts,
    deleteMutation,
  } = useEnvironmentCardActions({ t })

  const invalidateEnvironments = useCallback(() => {
    void queryClient.invalidateQueries({ queryKey: queryKeys.environments.all })
  }, [queryClient])

  const environmentsQuery = useQuery(ownEnvironmentsQuery)

  // 环境事实（注册表与连接租约，含心跳续租、断线与注销）由服务端在提交后推送 changed：
  // 只触发回读权威列表，不做固定轮询；订阅建立（首订与重连重订阅）
  // 与 resync 同样回读，关闭断线窗口。
  useResourceSync({ kind: 'environments' }, {
    sync: invalidateEnvironments,
    syncOn: (name) => name === 'changed',
  })

  // 完整列表是运行查询、状态回读、管理弹窗与刷新反馈的唯一事实来源。
  const environments = environmentsQuery.data ?? []

  // 运行快照对 READY 与有效 CONNECTING 都可读；只有 OFFLINE 没有有效 owner 租约。
  const runtimeQueries = useQueries({
    queries: environments.map((environment) => environmentRuntimeQueryOptions(environment)),
  })

  // 搜索与排序只改变卡片；运行快照仍按完整列表的 id 配对。
  const runtimeById = new Map(environments.map(({ id }, index) => [id, runtimeQueries[index]]))
  const cards = filterEnvironments(environments, deferredSearch)

  useEnvironmentStatusRecheck(environments, invalidateEnvironments)

  const managedEnvironment = environments.find(({ id }) => id === manageId)
  const liveInstallTarget = installTarget == null
    ? null
    : environments.find(({ id }) => id === installTarget.id) ?? installTarget
  const retryList = () => void environmentsQuery.refetch({ cancelRefetch: false })
  const retryButton = (
    <Button size="compact" variant="secondary" disabled={environmentsQuery.isFetching} onClick={retryList}>
      {t('shared.retry')}
    </Button>
  )

  return (
    <section className="screen active resource-page">
      <PageHeading title={t('settings.sections.environments')} count={environmentsQuery.data?.length}>
        <SearchField
          value={search}
          onChange={setSearch}
          placeholder={t('ai.environment.searchPlaceholder')}
          aria-label={t('ai.environment.searchLabel')}
        />
        {environmentsQuery.data != null && <Button onClick={() => setEditor({ mode: 'create' })}>
          <Plus size={16} aria-hidden="true" />{t('ai.environment.create')}
        </Button>}
        <div className="environment-refresh-slot">
          {environmentsQuery.isRefetchError && (
            <>
              <div className="environment-feedback environment-refresh-wide">
                <CircleAlert aria-hidden="true" />
                {t('ai.environment.refreshStale')}
                {retryButton}
              </div>
              <details className="environment-refresh-narrow">
                <summary className="environment-feedback">
                  <CircleAlert aria-hidden="true" />
                  {t('ai.environment.refreshFailed')}
                </summary>
                <div className="environment-feedback environment-refresh-details">
                  {t('ai.environment.refreshStale')}
                  {retryButton}
                </div>
              </details>
            </>
          )}
        </div>
      </PageHeading>
      <div className="screen-body resource-page-body">
        {environmentsQuery.data?.length === 0 && <StateBlock title={t('ai.environment.createDescription')} />}
        {environmentsQuery.data == null && (environmentsQuery.isLoading ? (
          <ResourceCardSkeleton variant="environment" label={t('ai.environment.loading')} />
        ) : environmentsQuery.isError && (
          <div className="environment-feedback">
            <CircleAlert aria-hidden="true" />
            <span role="status">{t('ai.environment.loadFailed')}</span>
            {retryButton}
          </div>
        ))}
        {environmentsQuery.data != null && deferredSearch.trim() !== '' && cards.length === 0 && (
          <StateBlock title={t('ai.environment.empty.noMatch')} />
        )}
        {environmentsQuery.data != null && (
          <ResourceGrid>
            {cards.map((environment) => {
              const runtimeQuery = runtimeById.get(environment.id)!
              const status = environment.status
              const capabilityStates = displayedEnvironmentCapabilities(environment).map((name) => ({
                name,
                state: environmentCapabilityState(environment, name),
              }))
              const hasUnavailableCapability = capabilityStates.some(({ state }) => state === 'unavailable')
              const neverConnected = status !== 'READY' && environment.lastSeenAt == null
              const runtimeUnavailable = status === 'OFFLINE' ||
                isEnvironmentRuntimeUnavailableError(runtimeQuery.error)
              const runtime = runtimeUnavailable || runtimeQuery.isError ? undefined : runtimeQuery.data
              const runtimeStatus = runtime?.status
              const configView = presentEnvironmentConfig(environment, runtime)
              const liveVersion = runtimeStatus?.daemonVersion?.trim()
              const lastVersion = runtimeQuery.data?.status.daemonVersion?.trim() || environment.daemonVersion?.trim()
              const daemonVersion = liveVersion || lastVersion || t('ai.environment.runtime.unreported')
              const receipt = updateReceipts[environment.id]
              const matchesReceipt = receipt != null && receipt.revision === runtime?.revision &&
                receipt.daemonVersion === runtimeStatus?.daemonVersion
              let runtimeText: string
              if (runtimeUnavailable) {
                runtimeText = t('ai.environment.runtime.unavailable')
              } else if (runtimeQuery.isError) {
                runtimeText = t('ai.environment.runtime.loadFailed')
              } else if (runtimeStatus == null) {
                runtimeText = t('ai.environment.runtime.loading')
              } else if (runtimeStatus.update) {
                runtimeText = formatUpdateProgress(runtimeStatus.update, t)
              } else if (matchesReceipt) {
                // 回执只描述命令返回时的状态，不覆盖后续运行快照。
                runtimeText = t(receipt.commandStatus === 'CURRENT'
                  ? 'ai.environment.update.current'
                  : 'ai.environment.update.sentUnconfirmed')
              } else {
                runtimeText = t('ai.environment.update.none')
              }

              const showConfigIssue = runtimeStatus && !runtimeStatus.update && !matchesReceipt &&
                (configView.state === 'failed' || configView.state === 'pendingApply')
              const rows: ResourceCardMetaRow[] = [
                // 同一信息行在兄弟卡片上共用同一标签：版本来源（实时或上次上报）不改写行名。
                [t('ai.environment.daemonVersion'), daemonVersion],
                {
                  label: t(showConfigIssue ? 'ai.environment.config.status' : 'ai.environment.updateStatus'),
                  value: showConfigIssue ? <EnvironmentConfigStatusBadge view={configView} />
                    : runtimeQuery.isError && !runtimeUnavailable ? (
                      <span className="environment-feedback">
                        <CircleAlert aria-hidden="true" />
                        {runtimeText}
                      </span>
                    ) : runtimeText,
                  wrap: true,
                },
              ]

              return (
                <ResourceCard
                  key={environment.id}
                  className="environment-card"
                  icon={<Box aria-hidden="true" />}
                  title={environment.name}
                  subtitle={environment.note || undefined}
                  badge={(
                    <Badge tone={neverConnected ? 'neutral' : connectionBadgeTone(status)} title={neverConnected ? undefined : status}>
                      {t(neverConnected ? 'ai.environment.install.notConnectedYet' : ENVIRONMENT_STATUS_LABEL_KEY[status])}
                    </Badge>
                  )}
                  meta={rows}
                  actions={(
                    <>
                      <Button
                        size="compact"
                        aria-label={`${t('ai.environment.installOverwrite')} ${environment.name}`}
                        onClick={() => setInstallTarget(environment)}
                      >
                        <Download aria-hidden="true" />
                        {t('ai.environment.installOverwrite')}
                      </Button>
                      <Button
                        variant="secondary"
                        size="compact"
                        aria-label={`${t('ai.environment.manage')} ${environment.name}`}
                        onClick={() => {
                          setConflict(null)
                          setManageId(environment.id)
                        }}
                      >
                        <SlidersHorizontal aria-hidden="true" />
                        {t('ai.environment.manage')}
                      </Button>
                      <Button variant="secondary" size="compact" aria-label={t('chatSpace.agentSharingTitle', { name: environment.name })}
                        onClick={() => setSharing(environment)}>{t('chatSpace.agentSharing')}</Button>
                      <Button variant="secondary" size="compact" aria-label={`${t('ai.environment.form.edit')} ${environment.name}`}
                        onClick={() => setEditor({ mode: 'edit', environment })}>
                        <Pencil aria-hidden="true" />{t('ai.environment.form.edit')}
                      </Button>
                      <Button variant="secondary" size="compact" danger aria-label={`${t('ai.environment.delete')} ${environment.name}`}
                        onClick={() => { setDeleteError(null); setDeleteTarget(environment) }}>
                        <Trash2 aria-hidden="true" />{t('ai.environment.delete')}
                      </Button>
                    </>
                  )}
                >
                  <div className="environment-capability-list" role="group" aria-label={environmentCapabilityLabel('environment.capability.list', locale)}>
                      {capabilityStates.map(({ name, state }) => (
                        <span key={name} className={`environment-capability is-${state}`}>
                          <span>{environmentCapabilityNameLabel(name, locale)}</span>
                          <span>{environmentCapabilityStateLabel(state, locale)}</span>
                        </span>
                      ))}
                      {hasUnavailableCapability && (
                        <div className="environment-capability-upgrade">
                          <span>{environmentCapabilityLabel('environment.capability.upgradePrompt', locale)}</span>
                          <Button size="compact" variant="secondary" onClick={() => {
                            setUpdateError(null)
                            setUpdateTarget(environment)
                          }}>
                            {t('ai.environment.update')}
                          </Button>
                        </div>
                      )}
                  </div>
                  {environment.configurationProblems.length > 0 && (
                    <ul className="environment-configuration-problems" aria-label={t('ai.environment.config.title')}>
                      {environment.configurationProblems.map((problem, index) => (
                        <li key={`${problem.capability}-${problem.version}-${problem.field ?? ''}-${index}`}>
                          <strong>{environmentCapabilityNameLabel(problem.capability, locale)}</strong>
                          <span className="environment-configuration-problem-field">
                            {problem.field ?? environmentCapabilityLabel('environment.configurationProblem.unknownField', locale)}
                          </span>
                          <span>{environmentCapabilityLabel('environment.configurationProblem.retained', locale)}</span>
                        </li>
                      ))}
                    </ul>
                  )}
                </ResourceCard>
              )
            })}
          </ResourceGrid>
        )}
      </div>

      {sharing && <SharingDialog kind="environments" id={sharing.id} name={sharing.name} onClose={() => setSharing(undefined)} />}
      {editor && (
        <EnvironmentConfigModal
          environment={editor.mode === 'edit' ? editor.environment : undefined}
          onClose={() => setEditor(null)}
          onCreated={(card) => {
            setEditor(null)
            setInstallTarget(card)
          }}
        />
      )}

      {updateTarget && (
        <ConfirmActionModal
          className="modal-touch-target"
          modal={{
            title: t('ai.environment.update'),
            description: t('ai.environment.updateConfirm', { name: updateTarget.name }),
            confirmLabel: t('ai.environment.update'),
            icon: 'refresh',
            error: updateError,
            onConfirm: () => updateMutation.mutate(updateTarget.id),
          }}
          pending={updateMutation.isPending}
          onClose={() => {
            setUpdateTarget(null)
            setUpdateError(null)
          }}
        />
      )}

      {deleteTarget && (() => {
        const isOnline = deleteTarget.status !== 'OFFLINE'
        return (
          <ConfirmActionModal
            className="modal-touch-target"
            modal={isOnline ? {
              title: t('ai.environment.delete'),
              description: t('ai.environment.deleteOnlineGuide', { name: deleteTarget.name }),
              confirmLabel: t('ai.environment.uninstall'),
              icon: 'delete',
              onConfirm: () => {
                setUninstallTarget(deleteTarget)
                setDeleteTarget(null)
                setDeleteError(null)
              },
            } : {
              title: t('ai.environment.delete'),
              description: t('ai.environment.deleteConfirm', { name: deleteTarget.name }),
              confirmLabel: t('ai.environment.delete'),
              icon: 'delete',
              tone: 'danger',
              error: deleteError,
              onConfirm: () =>
                deleteMutation.mutate({
                  id: deleteTarget.id,
                  expectedVersion: deleteTarget.version,
                }),
            }}
            pending={deleteMutation.isPending}
            onClose={() => {
              setDeleteTarget(null)
              setDeleteError(null)
            }}
          />
        )
      })()}

      {liveInstallTarget && (
        <EnvironmentInstallModal
          environment={liveInstallTarget}
          onClose={() => setInstallTarget(null)}
        />
      )}
      {uninstallTarget && (
        <EnvironmentInstallModal
          environment={uninstallTarget}
          uninstall
          onClose={() => setUninstallTarget(null)}
        />
      )}

      {managedEnvironment && (
        <EnvironmentManagementModal
          environment={managedEnvironment}
          onClose={() => setManageId(null)}
          actions={[
            { label: t('ai.environment.update'), run: () => {
              setUpdateError(null)
              setUpdateTarget(managedEnvironment)
            } },
            { label: t('ai.environment.uninstall'), run: () => setUninstallTarget(managedEnvironment) },
          ]}
        />
      )}

      <ConflictPresenter
        className="modal-touch-target"
        conflict={conflict}
        onRefresh={() => {
          clearAllTargets()
          setEditor(null)
          setManageId(null)
          void queryClient.invalidateQueries({ queryKey: queryKeys.environments.all })
        }}
        onClose={() => setConflict(null)}
      />
    </section>
  )
}
