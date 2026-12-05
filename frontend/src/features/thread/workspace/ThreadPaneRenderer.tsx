import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useLayoutEffect, useMemo, useRef, useState, type RefObject } from 'react'
import { useAccount } from '@/features/account/account-context'
import { useBoundBranchPanel } from '@/features/thread/runtime/controllers/useBoundBranchPanel'
import { useBoundThreadPanelViews } from '@/features/thread/runtime/controllers/useBoundThreadPanelViews'
import { RootInteractionsProvider } from '@/features/thread/runtime/interactions/root-interactions'
import { ActiveThreadTree } from '@/features/thread/runtime/panes/ActiveThreadTree'
import { ConnectedThreadView } from '@/features/thread/runtime/panes/ChildThreadView'
import { CompactionBranchView } from '@/features/thread/runtime/panes/CompactionBranchView'
import { RootThreadControlArea } from '@/features/thread/runtime/panes/RootThreadControlArea'
import { ThreadPane } from '@/features/thread/runtime/panes/ThreadPane'
import { ThreadNavigationContext, type ThreadNavigationOptions } from '@/features/thread/runtime/panes/thread-navigation-context'
import { isDebugCloseEscape } from '@/features/thread/runtime/panes/thread-presentation'
import { useActiveThreadTree } from '@/features/thread/runtime/queries/useActiveThreadTree'
import { useCompactionAvailability } from '@/features/thread/runtime/root-thread/useCompactionAvailability'
import { requestThreadSnapshotRefresh } from '@/features/thread/runtime/state/thread-snapshot-cache'
import { EntryBranchContext, EntryForkContext } from '@/features/thread/runtime/thread-panel/entry-branch-context'
import type { ThreadComposerHandle } from '@/features/thread/runtime/thread-panel/thread-composer-contract'
import {
  buildThreadCommands,
  type StopCommandAvailability,
  type ThreadCommand,
} from '@/features/thread/runtime/thread-panel/thread-commands'
import { useThreadProjection, type ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import { TempAttachmentContext } from '@/features/thread/runtime/thread-panel/messages/TempAttachmentChip'
import { bindTempAttachmentUpload } from '@/features/thread/composer/temp-attachments'
import { hasMessageContent } from '@/features/thread/composer/composer-parts'
import type { PaneRendererProps } from '@/features/workspace/pane-target'
import { workspaceKeys } from '@/features/workspace/queries'
import { ApiError, isNotFoundError, request } from '@/shared/api/client'
import { getBuiltinModelSelection } from '@/shared/api/contracts/ai-runtime'
import type { EnvironmentSummaryDTO, WorkspaceFolderDTO, WorkspaceTreeDTO } from '@/shared/api/generated/contracts'
import { useApplicationEvents } from '@/shared/app-events'
import { ConflictPresenter } from '@/shared/conflict/ConflictPresenter'
import { useI18n } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { TempFileError } from '@/platform/mux/tempFile'
import { Button } from '@/shared/ui/controls/Button'
import { Select } from '@/shared/ui/controls/Select'
import { hasActiveUiOverlay, isExternalFocusedElement, usePaneFocusIntentGuard } from './pane-focus-guard'
import { useComposerModels } from './useComposerModels'
import { TurnCutDialog } from './TurnCutDialog'
import './thread-workspace.css'

type Props = PaneRendererProps<{ kind: 'thread'; threadId: string }>
const emptyEnvironments: EnvironmentSummaryDTO[] = []

export function ThreadPaneRenderer(props: Props) {
  return <LoadedPane key={`${props.space.id}:${props.target.threadId}`} {...props} />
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
      const { blobId } = await request('GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive',
        { path: { spaceId: chatSpaceId, sessionId, receiptId } }, { signal })
      return blobId ? request('GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/blobs/{blobId}/download',
        { path: { spaceId: chatSpaceId, sessionId, blobId } }, { signal }) : null
    },
  } : null, [events, chatSpaceId, sessionId])
  const rootRef = useRef<HTMLDivElement>(null)
  const environments = useQuery({
    queryKey: queryKeys.environments.summaries,
    queryFn: () => request('GET /api/platform/environment-summaries', {}),
  }).data ?? emptyEnvironments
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
      ? <RootPane {...props} projection={projection} environments={environments} rootRef={rootRef} />
      : <ReadOnlyPane projection={projection} environments={environments} onUnsentChange={props.onUnsentChange} />}
  </TempAttachmentContext.Provider>
}

function ReadOnlyPane({ projection, environments, onUnsentChange }: {
  projection: ThreadProjection
  environments: EnvironmentSummaryDTO[]
  onUnsentChange: Props['onUnsentChange']
}) {
  useLayoutEffect(() => { onUnsentChange(false) }, [onUnsentChange])
  const unavailable = projection.unavailable || isNotFoundError(projection.snapshotQuery.error)
  return <ThreadPane projection={{ ...projection, unavailable }} environments={environments} activity={{}}
    views={{ initialConversationScrollTop: null }} />
}

function RootPane({
  active,
  onUnsentChange,
  projection,
  environments,
  replace,
  space,
  focusIntent,
  onConsumeFocusIntent,
  focusTree,
  rootRef,
}: Props & {
  projection: ThreadProjection
  environments: EnvironmentSummaryDTO[]
  rootRef: RefObject<HTMLDivElement | null>
}) {
  const { t } = useI18n()
  const cache = useQueryClient()
  const applicationEvents = useApplicationEvents()
  const { threadId, timeline, sessionId } = projection
  const placement = useQuery({
    queryKey: [...workspaceKeys.tree(space.id), 'temp-placement'],
    queryFn: ({ signal }) => request('GET /api/chat-spaces/{spaceId}/tree', { path: { spaceId: space.id } }, { signal }),
    select: snapshot => snapshot.items?.find(item => item.harnessSessionId === sessionId) ?? null,
    enabled: sessionId != null,
  }).data
  const forkPlacement = placement?.environmentId && placement.cwd
    ? { environmentId: placement.environmentId, cwd: placement.cwd }
    : null
  const tempUpload = useMemo(() => {
    if (!sessionId || !placement?.environmentId || !placement.cwd) return null
    return bindTempAttachmentUpload(applicationEvents, {
      chatSpaceId: space.id, sessionId, environmentId: placement.environmentId, cwd: placement.cwd,
    })
  }, [applicationEvents, placement, sessionId, space.id])
  const { controller, draft, settingsStatus, selectModel, setYoloEnabled, ...settings } = useBoundBranchPanel({ projection })
  const views = useBoundThreadPanelViews(threadId, projection)
  const { user } = useAccount()
  const composerRef = useRef<ThreadComposerHandle>(null)
  const tree = useActiveThreadTree(threadId)
  const models = useComposerModels()
  const [paletteOpen, setPaletteOpen] = useState(false)
  const [agentPickerOpen, setAgentPickerOpen] = useState(false)
  const [cut, setCut] = useState<{ kind: 'branch' | 'fork'; endEntryId: string; initialName: string }>()
  const [inspections, setInspections] = useState<({ threadId: string } & ThreadNavigationOptions)[]>([])
  const inspection = inspections.at(-1)
  const covered = inspection != null
  const debug = views.mode === 'debug'
  const composerDisabled = controller.disabled || !draft
  const unsent = hasMessageContent(controller.draft) || controller.pendingMessage != null
  useLayoutEffect(() => { onUnsentChange(unsent) }, [onUnsentChange, unsent])

  const snapshotRevision = projection.thread
    ? `${projection.thread.version}:${projection.thread.headEntryId}:${projection.thread.status}`
    : undefined
  const compactionState = useCompactionAvailability({
    bound: projection.bound,
    isRoot: projection.isRoot === true,
    boundThreadId: threadId,
    enabled: paletteOpen,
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
        : { disabled: false }
  const commands = buildThreadCommands({
    includeCompact: projection.isRoot === true,
    compactionState,
    compactPending: controller.compactPending,
    includeTree: focusTree != null,
    stopAvailability,
  })
  const agentCommand: ThreadCommand = {
    id: 'agent', label: 'agent', description: t('ai.runtime.draft.selectAgent'),
    disabled: settings.agentOptions.length === 0,
  }
  const combinedConflict = controller.conflict ?? settings.conflict
  const dismissCombinedConflict = () => {
    controller.dismissConflict()
    settings.dismissConflict()
  }

  useEffect(() => {
    if (!focusIntent) {
      return
    }
    if (!active || debug || covered) {
      onConsumeFocusIntent?.(focusIntent.token)
      return
    }
    if (composerDisabled) {
      return
    }
    const blockedByOverlay = hasActiveUiOverlay() || Boolean(rootRef.current?.closest('[inert]'))
    const stolenExternal = focusIntent.source === 'send' && isExternalFocusedElement(rootRef.current)
    if (!blockedByOverlay && !stolenExternal) {
      composerRef.current?.focus()
    }
    onConsumeFocusIntent?.(focusIntent.token)
  }, [active, composerDisabled, covered, debug, focusIntent, onConsumeFocusIntent, rootRef])

  function inspect(id: string, options?: ThreadNavigationOptions) {
    setInspections((previous) => id === threadId && !options?.afterEntryId ? [] : [...previous, { threadId: id, ...options }])
  }
  function back() {
    setInspections((previous) => previous.slice(0, -1))
  }
  function startCut(kind: 'branch' | 'fork', endEntryId: string) {
    const folders = cache.getQueryData<WorkspaceTreeDTO>(workspaceKeys.tree(space.id))?.folders ?? []
    const session = findSession(folders, sessionId)
    const names = new Set(session?.threads?.map(({ title }) => title))
    let number = 1
    while (names.has(t('ai.runtime.branch.suggestedTitle', { number }))) number += 1
    const title = session?.title ?? projection.thread?.name ?? ''
    setCut({ kind, endEntryId, initialName: kind === 'branch'
      ? t('ai.runtime.branch.suggestedTitle', { number })
      : t('ai.runtime.branch.suggestedFork', { title }) })
  }
  function handleCommand({ id }: ThreadCommand) {
    if (id === 'agent') setAgentPickerOpen((open) => !open)
    if (id === 'debug') views.switchMode('debug')
    if (id === 'stop') void controller.stopThread()
    if (id === 'compact') void controller.compactThread()
    if (id === 'tree') focusTree?.()
  }
  /** 退出 Debug 后把焦点交回 Composer；交互面板接管输入或弹窗打开时 Composer 自行放弃聚焦。 */
  function closeDebug() {
    views.switchMode('conversation')
    composerRef.current?.focus()
  }

  return <ThreadNavigationContext.Provider value={inspect}>
    <div ref={rootRef} className="workspace-thread-view" hidden={covered} onKeyDown={(event) => {
      if (debug && isDebugCloseEscape(event)) {
        event.preventDefault()
        event.stopPropagation()
        closeDebug()
      }
    }}>
      <RootInteractionsProvider rootThreadId={threadId} approvalsVisible={!debug && !covered}>
        <EntryBranchContext.Provider value={(id) => startCut('branch', id)}>
          <EntryForkContext.Provider value={forkPlacement ? (id) => startCut('fork', id) : null}>
            {debug && (
              <header className="workspace-thread-debug-header">
                <h2 className="workspace-thread-debug-title">{t('ai.runtime.debug.title')}</h2>
                <Button variant="secondary" size="compact" onClick={closeDebug}>{t('ai.runtime.debug.close')}</Button>
              </header>
            )}
            <ThreadPane projection={projection} environments={environments} views={views}
              activity={{
                widgets: <ActiveThreadTree tree={tree} currentThreadId={threadId} />,
                actionError: controller.actionError ?? controller.draftRestoreError ?? settings.settingsError ?? settings.yoloError,
                onDismissActionError: () => {
                  controller.dismissActionError()
                  settings.dismissSettingsError()
                  settings.dismissYoloError()
                },
                onStop: () => void controller.stopThread(),
                stopPending: controller.stopPending,
                stopPhase: controller.stopPhase,
              }}
              controls={<RootThreadControlArea rootThreadId={threadId} messages={timeline.messages} queuedMessages={timeline.queuedMessages}
                hidden={debug || covered}
                notice={<>
                  {agentPickerOpen && <Select compact aria-label={t('ai.runtime.draft.agent')}
                    placeholder={t('ai.runtime.draft.selectAgent')}
                    value={settings.agentOptions.find(({ label }) => label === draft?.agentName)?.value ?? ''}
                    options={settings.agentOptions} disabled={composerDisabled}
                    onChange={(id) => { settings.selectAgent(id); setAgentPickerOpen(false) }} />}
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
                  focusOnEscape: active,
                  scope: JSON.stringify([user?.id ?? '', threadId, placement?.environmentId, placement?.cwd]),
                  tempUpload,
                  onPartsChange: controller.setDraft,
                  onHistoryPartsChange: (parts) => controller.setDraft(parts, 'history'),
                  onSubmit: (payload, localDraft) => void controller.submitMessage(payload, localDraft),
                  commands: [...commands, agentCommand],
                  onCommand: handleCommand,
                  onCommandPaletteVisibilityChange: setPaletteOpen,
                  settings: draft && {
                    models: models.data ?? [],
                    modelSelection: getBuiltinModelSelection(draft.execution),
                    environmentName: draft.environmentName,
                    environments,
                    yoloEnabled: draft.yoloEnabled,
                    status: settingsStatus,
                    onModelChange: selectModel,
                    onEnvironmentChange: () => {},
                    onYoloChange: setYoloEnabled,
                  },
                }} />}
            />
          </EntryForkContext.Provider>
        </EntryBranchContext.Provider>
      </RootInteractionsProvider>
    </div>
    {inspection && (inspection.afterEntryId
      ? <CompactionBranchView key={inspection.afterEntryId} {...inspection} afterEntryId={inspection.afterEntryId} onBack={back} />
      : <ConnectedThreadView key={inspection.threadId} threadId={inspection.threadId} environments={environments} active={active}
        onParent={back} navigation={<Button variant="secondary" onClick={back}>{t('ai.runtime.childThread.back')}</Button>} />)}
    {cut && <TurnCutDialog kind={cut.kind} initialName={cut.initialName} turnEndEntryId={cut.endEntryId} hasUnsent={unsent}
      placement={forkPlacement} sourceThreadId={threadId} sessionId={sessionId} spaceId={space.id} onClose={() => setCut(undefined)}
      onCreated={(createdThreadId) => replace({ kind: 'thread', threadId: createdThreadId })} />}
    <ConflictPresenter
      className="modal-touch-target"
      conflict={combinedConflict}
      onRefresh={() => {
        dismissCombinedConflict()
        void requestThreadSnapshotRefresh(cache, applicationEvents, threadId)
        void cache.invalidateQueries({
          queryKey: queryKeys.threads.compactionAvailability(threadId),
          exact: true,
        })
      }}
      onRetry={controller.pendingMessage?.unknownOutcome
        ? () => {
            dismissCombinedConflict()
            void controller.retryPendingMessage()
          }
        : undefined}
      onClose={dismissCombinedConflict}
    />
  </ThreadNavigationContext.Provider>
}

function findSession(folders: WorkspaceFolderDTO[], sessionId: string): WorkspaceFolderDTO['resources'][number] | undefined {
  for (const folder of folders) {
    const found = folder.resources.find(({ kind, id }) => kind === 'SESSION' && id === sessionId)
      ?? findSession(folder.children, sessionId)
    if (found) return found
  }
}
