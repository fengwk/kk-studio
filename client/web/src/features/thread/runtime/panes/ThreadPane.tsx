import { cancelJob } from '@/shared/api/job-service'
import { ToolWorkdirContext } from '../thread-panel/messages/ToolWorkdirContext'
import { useCallback, useContext, type ReactNode } from 'react'
import { ArchivedSpaceContext } from '../archived-space-context'
import { AccountContext } from '@/features/account/account-context'
import {
  ThreadPanel,
  ThreadStatusFooter,
  type ThreadPanelActivityInput,
  type ThreadPanelMainView,
  type ThreadPanelTranscriptInput,
} from '@/features/thread/runtime/thread-panel'
import {
  ResourceBlobUrlContext,
  type ResourceBlobUrls,
} from '@/features/thread/runtime/thread-panel/messages/ResourceBlobUrlContext'
import { ResourceSessionContext } from '@/shared/ui/markdown/ResourceUriContext'
import { LocalSubagentHost } from '@/features/thread/runtime/local-subagents/LocalSubagentHost'
import { UnconfirmedExecutionsPanel } from '@/features/thread/runtime/panes/UnconfirmedExecutionsPanel'
import type { ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import { resolveSessionBlobUrls } from '@/shared/api/resource-service'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { type EnvironmentStatusIdentity } from '@/features/thread/runtime/thread-panel/thread-status-format'
import { isExitPendingStatus } from '@/shared/lib/thread-execution-status'
import type { StopOperationPhase } from '@/features/thread/runtime/thread-draft/useThreadStopOperation'
import { deriveThreadWorkPhase } from '@/features/thread/runtime/thread-timeline/thread-work-phase'
import { ToolCapabilityUpgradeContext, type ToolCapabilityEnvironment } from '@/features/thread/runtime/thread-panel/messages/ToolCapabilityUpgradeContext'

/** 会话已放置时保留身份；环境不在当前空间列表时不视为就绪。 */
export type ThreadPaneEnvironment = (EnvironmentStatusIdentity & {
  cwd?: string
  online: boolean
  /** Upgrade guidance for the Environments visible in this space. */
  capabilityEnvironments?: ToolCapabilityEnvironment[]
}) | null

/** 只读 Thread 视图的可选交互：仅根面板的 Debug 预检需要。 */
interface ThreadPaneActivityInput {
  actionError?: string | null
  onDismissActionError?: () => void
  /** EXIT_PENDING + RUNNABLE 时把“停止并处理”接到现有 Stop 流程；只读视图可不提供。 */
  onStop?: () => void
  stopPending?: boolean
  stopPhase?: StopOperationPhase
  widgets?: ReactNode
}

/**
 * 已绑定 Thread 的数据与视图组装：只读投影 -> timeline/Debug/usage -> ThreadPanel。
 *
 * 该组件只消费传入的投影，不查询、不订阅、也不挂载草稿/上传/人工执行 Hook，
 * 因此同一组件既是根面板的展示层，也是只读子代理视图的全部实现；两者的差别
 * 只在于调用方是否传入根控制区（`RootThreadControlArea`）作为 `controls`。
 * 未确认退出事实的“放弃等待”是唯一维护动作：它不写执行事实，必须随投影在
 * 根与可查看的子代理 Thread 上都可用；其余写入口仍只属于根控制区。
 */
/** 主视图与滚动恢复由调用方持有：根面板复用控制面的视图实例，只读视图自持。 */
interface ThreadPaneViews {
  mainView?: ThreadPanelMainView
  initialConversationScrollTop: number | null
}

export function ThreadPane({
  projection,
  environment,
  heading,
  controls,
  subagentControls,
  activity,
  views,
  permission,
}: {
  projection: ThreadProjection
  environment: ThreadPaneEnvironment
  heading?: ReactNode
  /** 输入与控制区：仅根面板传入；只读身份与导航由宿主单一顶栏呈现。 */
  controls?: ReactNode
  /** 查看原生子 Agent 时仍需处理的交互：仅根面板传入。 */
  subagentControls?: ReactNode
  activity: ThreadPaneActivityInput
  views: ThreadPaneViews
  permission?: {
    yoloEnabled: boolean
    disabled: boolean
    loading?: boolean
    error?: string | null
    onDismissError?: () => void
    onChange: (enabled: boolean) => void
  }
}) {
  const { t } = useI18n()
  const account = useContext(AccountContext)
  const archived = useContext(ArchivedSpaceContext)
  const isActor = Boolean(account?.user?.id) && projection.snapshotQuery.data?.currentActorId === account?.user?.id
  const canAppend = isActor && !archived
  const workPhase = projection.unavailable ? { kind: 'none' } as const : deriveThreadWorkPhase({
    thread: projection.thread,
    activeAssistantOutput: projection.activeAssistantOutput,
    entries: projection.entries,
    toolInvocations: projection.toolInvocations,
  })
  // 活跃执行中的 UNCONFIRMED 是正常在途事实，不进入异常/待处理面板；只有真正 EXIT_PENDING 才展示详情。
  const exitPending = !projection.unavailable && isExitPendingStatus(projection.thread?.status)
  const unconfirmedExecutions = exitPending ? projection.unconfirmedExecutions : []

  // 工作条文案与动画都只由这一份阶段事实派生。
  const phaseLabels = {
    'model-running': t('ai.runtime.thread.phase.generating'),
    'tool-running': t('ai.runtime.thread.phase.executingTool'),
    'materializing-result': t('ai.runtime.thread.phase.materializing'),
    'next-step': t('ai.runtime.thread.phase.nextStep'),
    none: '',
  }
  const waitingLabels = {
    environment: t('ai.runtime.tool.environment', {
      environment: workPhase.kind === 'waiting' ? workPhase.environmentName ?? '' : '',
    }),
    approval: t('ai.runtime.tool.approval'),
    input: t('ai.runtime.tool.input'),
    'exit-confirmation': projection.thread?.executionControl === 'STOPPED'
      ? t('ai.runtime.stop.exitPending')
      : t(unconfirmedExecutions.some(({ kind }) => kind === 'LOCAL_EXECUTION')
        ? 'ai.runtime.thread.localExitPending' : 'ai.runtime.thread.exitPending'),
    'async-result': projection.jobs.length > 0
      ? t(canAppend
        ? projection.jobs.length === 1 ? 'ai.runtime.job.waitingOwn.one' : 'ai.runtime.job.waitingOwn.other'
        : projection.jobs.length === 1 ? 'ai.runtime.job.waiting.one' : 'ai.runtime.job.waiting.other', { count: projection.jobs.length })
      : t(canAppend ? 'ai.runtime.job.waitingReceiptOwn' : 'ai.runtime.job.waitingReceipt'),
  }
  const phaseLabel = workPhase.kind === 'waiting'
    ? waitingLabels[workPhase.reason]
    : phaseLabels[workPhase.kind]

  const stopPhase = activity.stopPhase ?? 'idle'
  const stopWorkingLabel = stopPhase === 'requesting'
    ? t('ai.runtime.stop.requesting')
    : stopPhase === 'accepted'
      ? t('ai.runtime.stop.acceptedWaitingSnapshot')
      : null
  const stopWorkingActive = !projection.unavailable && stopWorkingLabel != null
  const baseWorking = !projection.timeline.compactionInProgress && workPhase.kind !== 'none'

  const transcript: ThreadPanelTranscriptInput = {
    messages: projection.timeline.messages,
    jobRuntime: {
      jobs: isActor ? projection.jobs : projection.jobs.map(job => ({ ...job, stoppable: false })),
      threadId: projection.threadId,
      controlId: projection.snapshotQuery.data?.activeControlId,
      onCancelJob: isActor && projection.snapshotQuery.data?.activeControlId
        ? async (jobId) => {
          await cancelJob(projection.threadId, jobId, projection.snapshotQuery.data!.activeControlId!)
          await projection.snapshotQuery.refetch()
        }
        : undefined,
    },
    queuedMessages: projection.timeline.queuedMessages,
    queuedCustomMessages: projection.queuedCustomMessages,
    loading: projection.messagesLoading,
    error: projection.messagesError,
    errorText: projection.unavailable ? t('ai.runtime.thread.unavailable') : undefined,
    onRetry: projection.unavailable ? undefined : projection.retrySnapshotSync,
    bodyRef: projection.bodyRef,
    initialScrollTop: views.initialConversationScrollTop,
    resetKey: projection.threadId,
  }
  const panelActivity: ThreadPanelActivityInput = {
    working: stopWorkingActive || baseWorking,
    workingLabel: stopWorkingLabel ?? phaseLabel,
    workingAction: isActor && activity.onStop && (projection.thread?.status === 'WAITING' || projection.jobs.length > 0)
      ? <Button variant="secondary" size="compact" className="thread-stop-all" disabled={activity.stopPending} onClick={activity.onStop}>{t('ai.runtime.job.stopAll')}</Button>
      : undefined,
    animated: !stopWorkingActive && (workPhase.kind === 'model-running' || workPhase.kind === 'tool-running'),
    widgets: unconfirmedExecutions.length === 0
      ? activity.widgets
      : (
        <>
          <UnconfirmedExecutionsPanel
            key={projection.threadId}
            threadId={projection.threadId}
            rootThreadId={projection.thread?.rootThreadId ?? ''}
            executionControl={projection.thread?.executionControl ?? 'RUNNABLE'}
            executions={unconfirmedExecutions}
            onStop={activity.onStop}
            stopPending={activity.stopPending}
          />
          {activity.widgets}
        </>
      ),
    actionError: activity.actionError ?? null,
    onDismissActionError: activity.onDismissActionError,
  }
  const sessionId = projection.sessionId || null
  const resolveBlobUrls = useBlobUrlResolver(sessionId)
  return (
    <ResourceSessionContext.Provider value={sessionId}>
      <ResourceBlobUrlContext.Provider value={resolveBlobUrls}>
        <ToolWorkdirContext.Provider value={environment?.cwd}>
        <ToolCapabilityUpgradeContext.Provider value={environment?.capabilityEnvironments ?? []}>
        <LocalSubagentHost threadId={projection.threadId} version={projection.thread?.version}
          messages={projection.timeline.messages} jobs={projection.jobs} controls={subagentControls}>
        <ThreadPanel
          heading={heading}
          transcript={transcript}
          mainView={views.mainView}
          controls={controls}
          activity={panelActivity}
          slots={{
            footer: projection.unavailable
              ? undefined
              : (
                <ThreadStatusFooter
                  environment={environment}
                  environmentReady={environment?.online}
                  branchUsage={projection.branchUsage}
                  contextWindow={projection.contextWindow}
                  driver={projection.thread?.branchSettings?.driver}
                  permission={permission}
                />
              ),
          }}
        />
        </LocalSubagentHost>
        </ToolCapabilityUpgradeContext.Provider>
        </ToolWorkdirContext.Provider>
      </ResourceBlobUrlContext.Provider>
    </ResourceSessionContext.Provider>
  )
}

/** 面板保持 API 无关：RESOURCE blob URL 由本适配层在渲染期经当前 Session 解析。 */
function useBlobUrlResolver(sessionId: string | null) {
  return useCallback(async (blobId: string): Promise<ResourceBlobUrls> => {
    if (!sessionId) {
      throw new Error('session is not available')
    }
    return resolveSessionBlobUrls(sessionId, blobId)
  }, [sessionId])
}
