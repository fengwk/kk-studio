import { useRef } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { useI18n } from '@/shared/i18n'
import { useApplicationEvents } from '@/shared/app-events'
import { ConflictPresenter } from '@/shared/conflict/ConflictPresenter'
import { Button } from '@/shared/ui/controls/Button'
import { ThreadPanel } from '@/features/thread/runtime/thread-panel'
import { MetaMessageBlock } from '@/features/thread/runtime/thread-panel/messages/MetaMessageBlock'
import { UnconfirmedExecutionsPanel } from '@/features/thread/runtime/panes/UnconfirmedExecutionsPanel'
import { useCompactionBranch } from '@/features/thread/runtime/queries/useCompactionBranch'
import { requestThreadSnapshotRefresh } from '@/features/thread/runtime/state/thread-snapshot-cache'
import { isExitPendingStatus } from '@/features/thread/runtime/thread-panel/thread-status-format'
import { createTurnUsageMetaMessage } from '@/features/thread/runtime/thread-timeline/meta-projection'
import { formatCompactTokens } from '@/features/thread/runtime/thread-timeline/content-utils'
import './child-thread-view.css'
import './compaction-branch-view.css'

/** 压缩执行复用只读对话外壳。Stop 与未确认退出放弃是仅有的状态控制操作。 */
export function CompactionBranchView({
  threadId,
  afterEntryId,
  onBack,
}: {
  threadId: string
  /** 分支 FORK 之前的切点。 */
  afterEntryId: string
  onBack: () => void
}) {
  const { t } = useI18n()
  const queryClient = useQueryClient()
  const applicationEvents = useApplicationEvents()
  const bodyRef = useRef<HTMLDivElement>(null)
  const { branch, thread, messages, running, unconfirmedExecutions, ...state } = useCompactionBranch(threadId, afterEntryId)
  const outcome = branch?.outcome
  const exitPendingStopped = isExitPendingStatus(thread?.status) && thread?.executionControl === 'STOPPED'
  const showStopButton = state.stopPending
    || state.stopReplayPending
    || (running && thread?.executionControl !== 'STOPPED')
  const status = state.stopPhase === 'requesting'
    ? t('ai.runtime.stop.requesting')
    : state.stopPhase === 'accepted'
      ? t('ai.runtime.stop.acceptedWaitingSnapshot')
      : exitPendingStopped
        ? t('ai.runtime.stop.exitPending')
        : outcome === 'STOPPED' || (!running && thread?.executionControl === 'STOPPED')
          ? t('ai.runtime.entry.compactionStopped')
          : outcome === 'FAILED' || outcome === 'CANCELLED'
            ? t('ai.runtime.entry.compactionFailed')
            : running
              ? t('ai.runtime.compactionBranch.generating')
              : null
  const candidate = !running && state.stopPhase === 'idle' && messages.length > 0
    ? t('ai.runtime.compactionBranch.candidate')
    : null
  const hasDiagnostics = branch != null && (
    branch.instruction != null || branch.modelCalls.length > 0 || branch.toolErrors.length > 0
  )
  return (
    <div className="bound-thread-view compaction-branch-view" data-testid="compaction-branch-view">
      <ThreadPanel
        heading={(
          <>
            <header className="compaction-branch-header">
              <Button variant="secondary" size="compact" onClick={onBack}>{t('ai.runtime.compactionBranch.back')}</Button>
              <h2 className="compaction-branch-title">{t('ai.runtime.compactionBranch.title')}</h2>
              <span className="thread-readonly-badge">{t('ai.runtime.childThread.readOnly')}</span>
              {showStopButton ? (
                <Button size="compact" variant="secondary" className="compaction-branch-stop"
                  disabled={state.stopPending} loading={state.stopPending} onClick={state.stop}>
                  {t(state.stopPending ? 'ai.runtime.compactionBranch.stopping' : 'ai.runtime.compactionBranch.stop')}
                </Button>
              ) : null}
            </header>
            {branch != null && (status != null || candidate != null) ? (
              <p className="compaction-branch-state" role="status">
                {[status, candidate].filter(Boolean).join(' · ')}
              </p>
            ) : null}
          </>
        )}
        transcript={{
          messages,
          queuedMessages: [],
          loading: state.isLoading,
          error: state.isError,
          errorText: t(state.unavailable ? 'ai.runtime.thread.unavailable' : 'ai.runtime.compactionBranch.loadFailed'),
          onRetry: state.unavailable ? undefined : state.refetch,
          emptyText: messages.length === 0 ? t('ai.runtime.compactionBranch.empty') : undefined,
          bodyRef,
          resetKey: threadId,
        }}
        activity={{
          working: false,
          actionError: state.stopError,
          onDismissActionError: state.dismissStopError,
          widgets: unconfirmedExecutions.length > 0 && thread != null ? (
            <UnconfirmedExecutionsPanel
              threadId={threadId}
              rootThreadId={thread.rootThreadId}
              expectedVersion={thread.version}
              executionControl={thread.executionControl}
              executions={unconfirmedExecutions}
              onStop={state.stop}
              stopPending={state.stopPending}
            />
          ) : undefined,
        }}
        slots={{ footer: hasDiagnostics ? (
          <details className="compaction-branch-diagnostics" key={threadId}>
            <summary>{t('ai.runtime.compactionBranch.diagnostics')}</summary>
            {branch.inheritedContextTokens != null ? (
              <p className="compaction-branch-context" data-testid="compaction-branch-inherited">
                {t('ai.runtime.compactionBranch.inheritedContext', {
                  tokens: formatCompactTokens(branch.inheritedContextTokens),
                })}
              </p>
            ) : null}
            {branch.instruction != null ? (
              <section aria-label={t('ai.runtime.compactionBranch.instruction')}>
                <h3>{t('ai.runtime.compactionBranch.instruction')}</h3>
                <pre className="compaction-branch-instruction">{branch.instruction}</pre>
              </section>
            ) : null}
            {branch.modelCalls.length > 0 ? (
              <section aria-label={t('ai.runtime.compactionBranch.modelCalls')}>
                <h3>{t('ai.runtime.compactionBranch.modelCalls')}</h3>
                {branch.modelCalls.map((call) => (
                  <div className="compaction-branch-call" key={call.entryId}>
                    <MetaMessageBlock message={createTurnUsageMetaMessage(call.entryId, call.usage, call.createdAt)} />
                  </div>
                ))}
              </section>
            ) : null}
            {branch.toolErrors.length > 0 ? (
              <section aria-label={t('ai.runtime.compactionBranch.toolErrors')}>
                <h3>{t('ai.runtime.compactionBranch.toolErrors')}</h3>
                {branch.toolErrors.map((toolError) => (
                  <div className="compaction-branch-tool-error" key={toolError.id}>
                    <strong>{toolError.toolName}</strong> {toolError.text}
                  </div>
                ))}
              </section>
            ) : null}
          </details>
        ) : undefined }}
      />
      <ConflictPresenter
        className="modal-touch-target"
        conflict={state.conflict}
        onRefresh={() => {
          state.dismissConflict()
          void requestThreadSnapshotRefresh(queryClient, applicationEvents, threadId)
        }}
        onClose={state.dismissConflict}
      />
    </div>
  )
}
