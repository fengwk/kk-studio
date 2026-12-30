import { formatAgentLabel } from '@/shared/lib/agent-label'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, useLocation } from 'react-router'
import { useContext, useEffect, useLayoutEffect, useMemo, useRef, useState, type RefObject } from 'react'
import { useAccount } from '@/features/account/account-context'
import { isAcceptingExecutionInput, isExecutionConverged } from '@/shared/lib/thread-execution-status'
import { DaemonUpgradeButton } from '@/features/environment/DaemonUpgradeButton'
import { ArchivedSpaceContext } from '@/features/thread/runtime/archived-space-context'
import { SystemContextProvider } from '@/features/thread/runtime/system-context-provider'
import { useBoundBranchPanel } from '@/features/thread/runtime/controllers/useBoundBranchPanel'
import { useBoundThreadPanelViews } from '@/features/thread/runtime/controllers/useBoundThreadPanelViews'
import { RootInteractionsProvider } from '@/features/thread/runtime/interactions/root-interactions'
import { EntryCutContext } from '@/features/thread/runtime/thread-panel/entry-branch-context'
import { ActiveThreadTree } from '@/features/thread/runtime/panes/ActiveThreadTree'
import { ConnectedThreadView } from '@/features/thread/runtime/panes/ChildThreadView'
import { CompactionBranchView } from '@/features/thread/runtime/panes/CompactionBranchView'
import { RootInteractionList, RootThreadControlArea } from '@/features/thread/runtime/panes/RootThreadControlArea'
import { ThreadPane, type ThreadPaneEnvironment } from '@/features/thread/runtime/panes/ThreadPane'
import { ThreadNavigationContext, type ThreadNavigationOptions } from '@/features/thread/runtime/panes/thread-navigation-context'
import { isDebugCloseEscape } from '@/features/thread/runtime/panes/thread-presentation'
import { useActiveThreadTree } from '@/features/thread/runtime/queries/useActiveThreadTree'
import { useThreadLocalModels } from '@/features/thread/runtime/queries/useThreadLocalModels'
import { useCompactionAvailability } from '@/features/thread/runtime/root-thread/useCompactionAvailability'
import { requestThreadSnapshotRefresh } from '@/features/thread/runtime/state/thread-snapshot-cache'
import type { ThreadComposerHandle } from '@/features/thread/runtime/thread-panel/thread-composer-contract'
import { resolveDisplayModel } from '@/features/thread/runtime/thread-panel/thread-display-model'
import {
  buildThreadCommands,
  type StopCommandAvailability,
  type ThreadCommand,
} from '@/features/thread/runtime/thread-panel/thread-commands'
import { useThreadProjection, type ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import { TempAttachmentContext } from '@/features/thread/runtime/thread-panel/messages/TempAttachmentChip'
import { bindTempAttachmentUpload } from '@/platform/app-events/temp-attachments'
import { hasMessageContent } from '@/features/thread/composer/composer-parts'
import type { PaneRendererProps } from '@/features/chat-space/pane-target'
import { chatSpaceTreeQuery } from '@/features/chat-space/chat-space-tree-query'
import { chatSpaceEnvironmentsQuery, chatSpaceKeys, threadMergeQuery, threadWorkspaceQuery } from '@/features/chat-space/queries'
import { ApiError, executeFetch, isNotFoundError, request, url } from '@/shared/api/client'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { threadEnvironmentCapabilityState } from '@/features/thread/runtime/thread-environment-capabilities'
import { useApplicationEvents } from '@/platform/app-events'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import { ConflictPresenter } from '@/shared/conflict/ConflictPresenter'
import { useI18n } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { TempFileError } from '@/platform/mux/tempFile'
import { Button } from '@/shared/ui/controls/Button'
import { hasActiveUiOverlay, usePaneFocusIntentGuard } from './pane-focus-guard'
import { useComposerModels } from './useComposerModels'
import { CreateBranchDialog, type BranchCut } from './CreateBranchDialog'
import { ForkSessionDialog } from './ForkSessionDialog'
import { ThreadMergePanel } from './ThreadMergePanel'
import { WorkspacePanel } from './WorkspacePanel'
import './thread-chat-space.css'

type Props = PaneRendererProps<{ kind: 'thread'; threadId: string }>

export function ThreadPaneRenderer(props: Props) {
  return (
    <SystemContextProvider>
      <ArchivedSpaceContext.Provider value={props.space.archivedAt != null}>
        <LoadedPane key={`${props.space.id}:${props.target.threadId}`} {...props} />
      </ArchivedSpaceContext.Provider>
    </SystemContextProvider>
  )
}

function LoadedPane(props: Props) {
  const projection = useThreadProjection(props.target.threadId)
  const events = useApplicationEvents()
  const chatSpaceId = props.space.id
  const sessionId = projection.sessionId
  const access = useMemo(() => sessionId ? {
    events, chatSpaceId,
    async archive(receiptId: string, signal: AbortSignal) {
      try {
        await request('POST /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive',
          { path: { spaceId: chatSpaceId, sessionId, receiptId } }, { signal, timeoutMs: 240_000 })
      } catch (error) {
        if (error instanceof ApiError && error.reason === 'ENVIRONMENT_OFFLINE') throw new TempFileError('OFFLINE')
        if (isNotFoundError(error)) throw new TempFileError('UNAVAILABLE')
        throw error
      }
    },
    async readArchive(receiptId: string, signal: AbortSignal) {
      const { archived } = await request('GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive',
        { path: { spaceId: chatSpaceId, sessionId, receiptId } }, { signal })
      if (!archived) return null
      const download = url('GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive/download',
        { path: { spaceId: chatSpaceId, sessionId, receiptId } })
      return executeFetch<Blob>(download, { signal, responseType: 'blob' })
    },
  } : null, [events, chatSpaceId, sessionId])
  const rootRef = useRef<HTMLDivElement>(null)
  const cache = useQueryClient()
  const placement = useQuery({
    ...chatSpaceTreeQuery(chatSpaceId),
    select: snapshot => sessionId == null ? null : snapshot.sessions.find(item => item.id === sessionId) ?? null,
  }).data
  const environmentId = placement?.environmentId
  const { data: environments } = useQuery({
    ...chatSpaceEnvironmentsQuery(chatSpaceId), enabled: environmentId != null,
  })
  useResourceSync(environmentId != null ? { kind: 'environments' } : null, {
    sync: () => cache.invalidateQueries({ queryKey: chatSpaceKeys.environments(chatSpaceId), exact: true }),
    syncOn: name => name === 'changed',
  })
  const placedEnvironment = environments?.find(item => item.id === environmentId)
  const placedThreadCwd = placement?.threads.find(thread => thread.id === props.target.threadId)?.cwd ?? placement?.cwd ?? undefined
  const workspaceStatus = useQuery(threadWorkspaceQuery(chatSpaceId, props.target.threadId)).data
  const branchCwd = workspaceStatus?.cwd ?? placedThreadCwd
  const { user } = useAccount()
  const isEnvironmentOwner = placedEnvironment != null && placedEnvironment.ownerId === user?.id
  const fileCapabilityUnavailable = threadEnvironmentCapabilityState(placedEnvironment, 'file') === 'unavailable'
  const localAgentCapabilityUnavailable = threadEnvironmentCapabilityState(placedEnvironment, 'local-agent') === 'unavailable'
  const capabilityEnvironments = (environments ?? []).map(item => ({
    environmentId: item.id,
    isOwner: item.ownerId === user?.id,
    ...(item.ownerId === user?.id && item.status === 'READY' && (item.capabilities?.length ?? 0) > 0
      ? { action: <DaemonUpgradeButton environmentId={item.id} name={item.name} /> }
      : {}),
  }))
  const environment: ThreadPaneEnvironment = environmentId == null ? null : {
    environmentId,
    environmentName: placedEnvironment?.name,
    online: placedEnvironment?.status === 'READY',
    capabilityEnvironments,
    cwd: branchCwd,
  }
  const unavailable = projection.unavailable || isNotFoundError(projection.snapshotQuery.error)
  const editableRoot = projection.isRoot === true && !unavailable

  const { focusIntent, onConsumeFocusIntent } = props

  usePaneFocusIntentGuard({
    focusIntent,
    active: props.active,
    rootRef,
    onInvalidate: onConsumeFocusIntent,
  })

  useEffect(() => {
    const token = focusIntent?.token
    if (token != null && (projection.isRoot === false || unavailable)) {
      onConsumeFocusIntent?.(token)
    }
  }, [focusIntent?.token, onConsumeFocusIntent, projection.isRoot, unavailable])

  return <TempAttachmentContext.Provider value={access}>
    {editableRoot
      ? <RootPane {...props} projection={projection} placement={placement} environment={environment}
        fileCapabilityUnavailable={fileCapabilityUnavailable}
        localAgentCapabilityUnavailable={localAgentCapabilityUnavailable}
        isEnvironmentOwner={isEnvironmentOwner} rootRef={rootRef} />
      : <ReadOnlyPane projection={projection} environment={environment} spaceId={chatSpaceId} threadId={props.target.threadId} onUnsentChange={props.onUnsentChange} open={props.open} openBeside={props.openBeside} />}
  </TempAttachmentContext.Provider>
}

function ReadOnlyPane({ projection, environment, spaceId, threadId, onUnsentChange, open, openBeside }: Pick<Props, 'open' | 'openBeside'> & {
  projection: ThreadProjection
  environment: ThreadPaneEnvironment
  spaceId: string
  threadId: string
  onUnsentChange: Props['onUnsentChange']
}) {
  useLayoutEffect(() => { onUnsentChange(false) }, [onUnsentChange])
  const unavailable = projection.unavailable || isNotFoundError(projection.snapshotQuery.error)
  return <ThreadPane projection={{ ...projection, unavailable }} environment={environment} activity={{}}
    heading={<WorkspacePanel spaceId={spaceId} threadId={threadId} fallbackCwd={environment?.cwd} canRebuild={false}
       ide={environment ? { environmentId: environment.environmentId, open, openBeside } : undefined} />}
    views={{ initialConversationScrollTop: null }} />
}

function RootPane({
  active,
  space,
  onUnsentChange,
  projection,
  placement,
  environment,
  fileCapabilityUnavailable,
  localAgentCapabilityUnavailable,
  isEnvironmentOwner,
  focusIntent,
  onConsumeFocusIntent,
  focusTree,
  replace,
  open,
  openBeside,
  rootRef,
}: Props & {
  projection: ThreadProjection
  placement: ChatSpaceTreeDTO['sessions'][number] | null | undefined
  environment: ThreadPaneEnvironment
  fileCapabilityUnavailable: boolean
  localAgentCapabilityUnavailable: boolean
  isEnvironmentOwner: boolean
  rootRef: RefObject<HTMLDivElement | null>
}) {
  const { t } = useI18n()
  const location = useLocation()
  const cache = useQueryClient()
  const applicationEvents = useApplicationEvents()
  const { threadId, timeline, sessionId } = projection
  const archived = useContext(ArchivedSpaceContext)
  const threadCwd = environment?.cwd
  const forkPlacement = !archived && placement?.environmentId
    ? { environmentId: placement.environmentId, cwd: threadCwd ?? '' }
    : null
  const tempUpload = useMemo(() => {
    if (archived || !sessionId || !placement?.environmentId || !threadCwd || fileCapabilityUnavailable) return null
    return bindTempAttachmentUpload(applicationEvents, {
      chatSpaceId: space.id, sessionId, threadId, environmentId: placement.environmentId, cwd: threadCwd,
    })
  }, [applicationEvents, archived, fileCapabilityUnavailable, placement, sessionId, threadId, threadCwd, space.id])
  const { controller, draft, selectModel, selectLocalModel, clearModelOverride, setYoloEnabled, ...settings } = useBoundBranchPanel({ projection, spaceId: space.id, environmentId: environment?.environmentId ?? placement?.environmentId ?? null })
  const views = useBoundThreadPanelViews(threadId, projection)
  const { user, expired } = useAccount()
  const composerRef = useRef<ThreadComposerHandle>(null)
  const [browsingLocalModels, setBrowsingLocalModels] = useState(false)
  const tree = useActiveThreadTree(threadId)
  const models = useComposerModels()
  const [branchCut, setBranchCut] = useState<BranchCut>()
  const [fork, setFork] = useState<{ endEntryId: string; title: string }>()
  const mergeQuery = useQuery(threadMergeQuery(space.id, threadId, Boolean(placement) && !archived))
  const mergeLocked = mergeQuery.data?.active != null
  useEffect(() => {
    if (!mergeLocked) return
    setBranchCut(undefined)
    setFork(undefined)
  }, [mergeLocked])
  useEffect(() => {
    if (archived) {
      setBranchCut(undefined)
      setFork(undefined)
      setBrowsingLocalModels(false)
    }
  }, [archived])
  const [inspections, setInspections] = useState<({ threadId: string } & ThreadNavigationOptions)[]>([])
  const inspection = inspections.at(-1)
  const covered = inspection != null
  const debug = views.mode === 'debug'
  const composerDisabled = controller.disabled || !draft || mergeLocked
  const unsent = hasMessageContent(controller.draft) || controller.pendingMessage != null
  useLayoutEffect(() => { onUnsentChange(unsent) }, [onUnsentChange, unsent])

  const { activeControlId, currentActorId, localRuntimeCapabilities } = projection.snapshotQuery.data ?? {}
  const thread = projection.thread
  const threadSettings = thread?.branchSettings
  const selectedAgent = settings.selectedAgent
  const threadEnvironmentName = threadSettings?.agentEnvironmentName ?? null
  const displayModel = resolveDisplayModel({
    activeTurn: Boolean(activeControlId),
    threadSettings,
    draft,
    selectedAgent,
    selectedAgentResolved: settings.selectedAgentResolved,
    models: models.data ?? null,
    agentDefaultLabel: t('ai.runtime.composer.agentDefault'),
  })
  // 输入控件跟随下一条消息的 Agent；压缩与交互作用于 Thread 已有的执行。
  const driver = displayModel.driver
  const threadDriver = threadSettings?.driver ?? null
  const stopInProgress = controller.stopBlocksInput
  const canAppend = Boolean(activeControlId) && isAcceptingExecutionInput(thread?.status)
    && thread?.executionControl !== 'STOPPED' && !stopInProgress
  const canStart = isExecutionConverged(thread?.status) && !activeControlId && !stopInProgress
  const canPickAgent = canStart && !mergeLocked && !composerDisabled && settings.agentOptions.length > 0
  const noAgentsAvailable = settings.agentOptionsLoaded && settings.agentOptions.length === 0
  const draftAgentName = selectedAgent?.name
    ?? (draft?.agentId === threadSettings?.agentId ? threadSettings?.agentName ?? null : null)
  const agentLabel = activeControlId
    ? formatAgentLabel(threadSettings?.agentName ?? null, threadEnvironmentName)
    : draft
      ? formatAgentLabel(draftAgentName, selectedAgent?.environmentName ?? threadEnvironmentName)
      : t('ai.runtime.draft.selectAgent')
  const agentDisabledReasonKey: ThreadCommand['disabledReasonKey'] = !canStart ? 'ai.runtime.draft.agentWhenIdle'
    : noAgentsAvailable ? 'chatSpace.sessionNoAgent' : undefined
  const canOverride = canStart && !mergeLocked && selectedAgent?.owned === true
  const canPickModel = canOverride && selectedAgent?.driver === 'builtin'
  const localAgent = canOverride && selectedAgent?.driver === 'local' ? selectedAgent : null
  const localModels = useThreadLocalModels(threadId, localAgent?.id ?? '', browsingLocalModels && localAgent != null)
  const localAgentSendBlocked = localAgentCapabilityUnavailable && (localAgent != null || driver === 'local')
  const missingAgentWithChoices = !activeControlId && draft != null && settings.agentOptionsLoaded
    && selectedAgent == null && settings.agentOptions.length > 0
  const modelLabel = displayModel.modelLabel
  const modelSelection = displayModel.modelSelection
  const localModelSelection = displayModel.localModelSelection
  // Permission writes use the active turn owner when active, or starter authorization while idle.
  // A Local runtime that cannot ask before running has nothing to switch; unknown before the first run.
  const showPermission = driver === 'builtin'
    || (driver === 'local' && (threadDriver !== 'local' || localRuntimeCapabilities?.approvals !== false))
  const canChangePermission = (canAppend || canStart) && !mergeLocked
  const snapshotRevision = projection.thread
    ? `${projection.thread.version}:${projection.thread.headEntryId}:${projection.thread.status}`
    : undefined
  // Frozen Local capability enables discovery, not authorization to compact.
  const canDiscoverLocalCompact = threadDriver === 'local' && localRuntimeCapabilities?.compact === true
    && controller.compactionIdle
  const compactionState = useCompactionAvailability({
    bound: projection.bound,
    isRoot: projection.isRoot === true,
    boundThreadId: threadId,
    enabled: !mergeLocked && !archived && controller.compactionIdle && (threadDriver === 'builtin' || canDiscoverLocalCompact),
    snapshotRevision,
  })
  const stopAvailability: StopCommandAvailability = controller.stopPending
    ? {
        disabled: true,
        disabledReasonKey: controller.stopPhase === 'requesting'
          ? 'ai.runtime.stop.requesting'
          : 'ai.runtime.stop.acceptedWaitingSnapshot',
      }
    : controller.stopReplayPending
      ? {
          disabled: false,
          descriptionKey: 'ai.runtime.stop.retryPending',
        }
      : projection.thread?.executionControl === 'STOPPED'
        ? {
            disabled: true,
            disabledReasonKey: 'ai.runtime.stop.alreadyStopped',
          }
        : { disabled: !activeControlId && !projection.unconfirmedExecutions.some(item => item.kind === 'LOCAL_EXECUTION') }
  const commands = buildThreadCommands({
    includeCompact: !mergeLocked && projection.isRoot === true && (canDiscoverLocalCompact || (threadDriver === 'builtin' && !(
      compactionState?.status === 'ready' && compactionState.availability.disabledReason === 'EXECUTION_UNSUPPORTED'
    ))),
    compactionState: controller.compactionIdle ? compactionState : { status: 'busy' },
    compactPending: controller.compactPending,
    includeTree: focusTree != null,
    stopAvailability,
  }).filter(({ id }) => id !== 'models' || canPickModel)
    .map(command => command.id === 'agent'
      ? { ...command, disabled: !canPickAgent, disabledReasonKey: agentDisabledReasonKey }
      : command)
  if (!mergeLocked && placement && thread && projection.entries.some(entry => entry.entryId === thread.headEntryId && entry.entryType === 'TURN_END')) {
    commands.push({ id: 'branch', label: 'branch', descriptionKey: 'ai.runtime.branch.fromHead', description: '' })
  }
  useEffect(() => {
    if (!focusIntent) {
      return
    }
    if (archived || !active || debug || covered) {
      onConsumeFocusIntent?.(focusIntent.token)
      return
    }
    if (composerDisabled) {
      return
    }
    const blockedByOverlay = hasActiveUiOverlay() || Boolean(rootRef.current?.closest('[inert]'))
    if (!blockedByOverlay) {
      composerRef.current?.focus()
    }
    onConsumeFocusIntent?.(focusIntent.token)
  }, [active, archived, composerDisabled, covered, debug, focusIntent, onConsumeFocusIntent, rootRef])

  function inspect(id: string, options?: ThreadNavigationOptions) {
    setInspections((previous) => id === threadId && !options?.afterEntryId ? [] : [...previous, { threadId: id, ...options }])
  }
  function back() {
    setInspections((previous) => previous.slice(0, -1))
  }
  function startFork(endEntryId: string) {
    const sessionTitle = placement?.title ?? projection.thread?.name ?? ''
    setFork({ endEntryId, title: t('ai.runtime.branch.suggestedFork', { title: sessionTitle }) })
  }
  function handleCommand({ id }: ThreadCommand) {
    if (mergeLocked && (id === 'compact' || id === 'branch')) return
    if (id === 'branch' && thread) setBranchCut({ expectedHeadEntryId: thread.headEntryId })
    if (id === 'debug') views.switchMode('debug')
    if (id === 'stop') void controller.stopThread()
    if (id === 'compact' && compactionState?.status === 'ready' && compactionState.availability.available) {
      void controller.compactThread()
    }
    if (id === 'tree') focusTree?.()
  }
  /** 退出 Debug 后把焦点交回 Composer；归档或弹窗打开时 Composer 自行放弃聚焦。 */
  function closeDebug() {
    views.switchMode('conversation')
    composerRef.current?.focus()
  }

  // 归档只卸载写入口，保留控制器中的草稿、待确认请求与停止回执。
  const ownsExecution = user != null && (currentActorId === user.id || projection.unconfirmedExecutions.some(
    item => item.kind === 'LOCAL_EXECUTION' && item.actorId === user.id,
  ))
  const showStop = controller.stopReplayPending || controller.stopPending || (ownsExecution && !stopAvailability.disabled)
  const interactionsEnabled = !archived && !stopInProgress && thread?.executionControl !== 'STOPPED' && isAcceptingExecutionInput(thread?.status)
  const nativeQuestionControlId = canAppend && localRuntimeCapabilities?.answer === true ? activeControlId ?? undefined : undefined
  const archivedControls = <div className="thread-archived-actions">
    <Button variant="secondary" size="compact" onClick={() => views.switchMode('debug')}>{t('ai.runtime.debug.title')}</Button>
    {showStop && <Button variant="secondary" size="compact" disabled={controller.stopPending}
      onClick={() => void controller.stopThread()}>{t('ai.runtime.job.stopAll')}</Button>}
  </div>

  return <ThreadNavigationContext.Provider value={inspect}>
    <div ref={rootRef} className="chat-space-thread-view" hidden={covered} onKeyDown={(event) => {
      if (debug && isDebugCloseEscape(event)) {
        event.preventDefault()
        event.stopPropagation()
        closeDebug()
      }
    }}>
      <RootInteractionsProvider rootThreadId={threadId}>
        <EntryCutContext.Provider value={!mergeLocked && forkPlacement ? {
          branch: turnEndEntryId => setBranchCut({ turnEndEntryId }), fork: startFork,
        } : null}>
            {debug && (
              <header className="chat-space-thread-debug-header">
                <h2 className="chat-space-thread-debug-title">{t('ai.runtime.debug.title')}</h2>
                <Button variant="secondary" size="compact" onClick={closeDebug}>{t('ai.runtime.debug.close')}</Button>
              </header>
            )}
            <ThreadPane projection={projection} environment={environment} views={views}
              heading={<>
                <WorkspacePanel spaceId={space.id} threadId={threadId} placement={placement} fallbackCwd={threadCwd}
                   canRebuild={!archived && !expired && canStart && !mergeLocked}
                   ide={environment ? { environmentId: environment.environmentId, environmentName: environment.environmentName, open, openBeside } : undefined} />
                {archived ? undefined : <ThreadMergePanel
                spaceId={space.id}
                targetThreadId={threadId}
                targetTitle={thread?.name || placement?.title || threadId}
                targetAgentName={threadSettings?.agentName}
                targetHeadEntryId={thread?.headEntryId}
                threads={placement?.threads ?? []}
                workspaceMode={placement?.workspaceMode}
                canMerge={!archived && canStart && !mergeLocked}
                merge={mergeQuery.data}
                mergeError={mergeQuery.isError && !mergeQuery.data}
                onRefreshMerge={() => void mergeQuery.refetch()}
              />}
              </>}
              permission={!archived && showPermission && draft ? {
                yoloEnabled: draft.yoloEnabled,
                disabled: !canChangePermission || settings.yoloPending,
                loading: settings.yoloPending,
                error: settings.yoloError,
                onDismissError: settings.dismissYoloError,
                onChange: setYoloEnabled,
              } : undefined}
              activity={{
                widgets: <ActiveThreadTree tree={tree} currentThreadId={threadId} />,
                actionError: controller.actionError ?? controller.draftRestoreError,
                onDismissActionError: controller.dismissActionError,
                onStop: !archived && (activeControlId || projection.unconfirmedExecutions.some(item => item.kind === 'LOCAL_EXECUTION'))
                  ? () => void controller.stopThread() : undefined,
                stopPending: controller.stopPending,
                stopPhase: controller.stopPhase,
              }}
              subagentControls={interactionsEnabled && !debug && !covered && threadDriver === 'local'
                ? <RootInteractionList rootThreadId={threadId} localOnly nativeQuestionControlId={nativeQuestionControlId} /> : undefined}
              controls={<RootThreadControlArea rootThreadId={threadId} messages={timeline.messages} queuedMessages={timeline.queuedMessages}
                hidden={debug || covered}
                interactionsEnabled={interactionsEnabled}
                localInteractionsOnly={threadDriver === 'local'}
                nativeQuestionControlId={nativeQuestionControlId}
                notice={archived ? archivedControls : <>
                  {localAgentSendBlocked && <div className="thread-draft-notice" role="status">
                    {t(isEnvironmentOwner
                      ? 'ai.runtime.composer.localAgentUnavailable'
                      : 'ai.runtime.composer.localAgentUnavailable.shared')}
                  </div>}
                  {canStart && noAgentsAvailable && <div className="thread-draft-notice">
                    <span>{t('chatSpace.sessionNoAgent')}</span>
                    <Link to="/settings/agents" state={{ from: `${location.pathname}${location.search}${location.hash}` }}>
                      {t('chatSpace.openAgentSettings')}
                    </Link>
                  </div>}
                  {canStart && missingAgentWithChoices && <div className="thread-draft-notice" role="status">
                    {t('ai.runtime.draft.agentDeleted')}
                  </div>}
                  {controller.pendingMessage?.unknownOutcome && <div className="thread-draft-notice">
                    <Button disabled={controller.pending} onClick={() => void controller.retryPendingMessage()}>{t('shared.conflict.retry')}</Button>
                    <Button variant="secondary" disabled={controller.pending} onClick={controller.abandonPendingMessage}>{t('shared.cancel')}</Button>
                  </div>}
                </>}
                composer={{
                  composerRef,
                  parts: controller.draft,
                  pending: controller.pending,
                  disabled: composerDisabled,
                  sendDisabled: mergeLocked || localAgentSendBlocked || (!canAppend && (!canStart || (!settings.selectedAgent && !controller.pendingMessage?.unknownOutcome))),
                  attachmentsDisabled: fileCapabilityUnavailable,
                  attachmentsUnavailableShared: fileCapabilityUnavailable && !isEnvironmentOwner,
                  focusOnEscape: active,
                  scope: JSON.stringify([user?.id ?? '', threadId, placement?.environmentId, threadCwd]),
                  tempUpload,
                  onPartsChange: controller.setDraft,
                  onHistoryPartsChange: (parts) => controller.setDraft(parts, 'history'),
                  onSubmit: (payload, localDraft) => {
                    if (!mergeLocked) void controller.submitMessage(payload, localDraft)
                  },
                  commands,
                  onCommand: handleCommand,
                  settings: draft && {
                    models: canPickModel ? models.data ?? [] : [],
                    modelSelection,
                    isLocal: driver === 'local',
                    localModel: localAgent ? {
                      catalog: localModels,
                      onBrowseChange: setBrowsingLocalModels,
                      selection: localModelSelection,
                      onChange: selectLocalModel,
                    } : undefined,
                    overrideActive: displayModel.overrideActive,
                    onUseAgentDefault: canOverride ? clearModelOverride : undefined,
                    modelLabel,
                    agent: {
                      label: agentLabel,
                      value: activeControlId ? '' : draft?.agentId ?? '',
                      options: settings.agentOptions,
                      disabled: !canPickAgent,
                      onChange: settings.selectAgent,
                    },
                    showModel: canPickModel || localAgent != null,
                    showImageCountWarning: driver === 'builtin',
                    onModelChange: selectModel,
                  },
                }} />}
            />
        </EntryCutContext.Provider>
      </RootInteractionsProvider>
    </div>
    {inspection && (inspection.afterEntryId
      ? <CompactionBranchView key={inspection.afterEntryId} {...inspection} afterEntryId={inspection.afterEntryId} onBack={back} />
      : <ConnectedThreadView key={inspection.threadId} threadId={inspection.threadId}
        environment={environment} active={active}
        onParent={back} navigation={<Button variant="secondary" onClick={back}>{t('ai.runtime.childThread.back')}</Button>} />)}
    {!archived && branchCut && <CreateBranchDialog cut={branchCut} spaceId={space.id} sourceThreadId={threadId}
      title={t('ai.runtime.branch.suggestedBranch', { title: thread?.name ?? '' })}
      agentOptions={settings.agentOptions} agentId={draft?.agentId ?? settings.selectedAgent?.id}
      workspaceMode={placement?.workspaceMode} environmentId={placement?.environmentId}
      onClose={() => setBranchCut(undefined)} onCreated={createdThreadId => {
        setBranchCut(undefined)
        openBeside({ kind: 'thread', threadId: createdThreadId })
      }} />}
    {fork && sessionId && forkPlacement && <ForkSessionDialog title={fork.title} space={space}
      sourceSessionId={sessionId} sourceThreadId={threadId} turnEndEntryId={fork.endEntryId}
      placement={forkPlacement} hasUnsent={unsent} onClose={() => setFork(undefined)}
      onCreated={createdThreadId => {
        setFork(undefined)
        replace({ kind: 'thread', threadId: createdThreadId })
      }} />}
    <ConflictPresenter
      className="modal-touch-target"
      conflict={controller.conflict}
      onRefresh={() => {
        controller.dismissConflict()
        void requestThreadSnapshotRefresh(cache, applicationEvents, threadId)
        void cache.invalidateQueries({
          queryKey: queryKeys.threads.compactionAvailability(threadId),
        })
      }}
      onRetry={!archived && !controller.pending && controller.pendingMessage?.unknownOutcome
        && controller.conflict?.retryMessageKey === controller.pendingMessage.idempotencyKey
        ? () => {
            controller.dismissConflict()
            void controller.retryPendingMessage()
          }
        : undefined}
      onClose={controller.dismissConflict}
    />
  </ThreadNavigationContext.Provider>
}
