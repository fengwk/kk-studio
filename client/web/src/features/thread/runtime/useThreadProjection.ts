import { useMemo, useRef } from 'react'
import { overlayThreadTimeline, prepareThreadTimeline } from './thread-timeline/thread-timeline-builder'
import { isThreadWorking } from '@/features/thread/runtime/thread-timeline/thread-timeline'
import { overlayThreadEvents, scanDurableEntries } from '@/features/thread/runtime/thread-timeline/thread-events'
import { aggregateEntryUsage } from '@/features/thread/runtime/thread-timeline/turn-usage'
import { useAgentThreadQueries } from '@/features/thread/runtime/queries/useAgentThreadQueries'
import { useHarnessThreadRealtime } from '@/features/thread/runtime/thread-realtime/useHarnessThreadRealtime'
import { extractQueuedCustomMessages } from '@/features/thread/runtime/state/queued-custom-messages'
import { useI18n } from '@/shared/i18n'

/** 只读 Thread 投影的完整形状：控制面（controller）是它的超集。 */
export type ThreadProjection = ReturnType<typeof useThreadProjection>

/**
 * 只读 Thread 投影：快照查询、实时流、timeline/events、usage 与运行时展示标签。
 *
 * 该 hook 不持有任何编辑草稿、上传注册表或人工执行 mutation，因此子代理观察视图
 * 可以只挂载它；根控制区在此基础上再叠加 {@link useAgentThreadController} 的控制面。
 * 一份投影只有这一个所有者，控制面与只读视图共用同一结果，不重复查询与订阅。
 */
export function useThreadProjection(threadId: string) {
  const {
    unavailable,
    thread,
    sessionId,
    entries,
    queuedCommands: cachedCommands,
    activeAssistantOutput: cachedAssistantOutput,
    toolInvocations: cachedToolInvocations,
    generationFailures,
    stopReceipts,
    unconfirmedExecutions,
    snapshotQuery,
    snapshotSyncError,
    retrySnapshotSync,
  } = useAgentThreadQueries(threadId)
  const queuedCommands = useMemo(() => unavailable ? [] : cachedCommands, [cachedCommands, unavailable])
  const toolInvocations = useMemo(() => unavailable ? [] : cachedToolInvocations, [cachedToolInvocations, unavailable])
  const activeAssistantOutput = unavailable ? null : cachedAssistantOutput
  const bound = Boolean(thread)
  const snapshotSyncMessage = snapshotSyncError
  const snapshotSyncErrorValue = useMemo(
    () => snapshotSyncMessage == null ? null : new Error(snapshotSyncMessage),
    [snapshotSyncMessage],
  )
  const realtime = useHarnessThreadRealtime(
    threadId,
    !unavailable && Boolean(threadId) && snapshotQuery.data != null,
    thread?.version,
    activeAssistantOutput,
    toolInvocations,
    generationFailures,
  )
  const contextWindow = thread?.contextWindow ?? null
  const { t, locale } = useI18n()
  // durable 与 overlay 投影内部经 translate/getLocale 生成文案；locale 变化必须失效缓存，依赖数组据此声明。
  const history = useMemo(() => {
    void locale
    return prepareThreadTimeline(entries, contextWindow)
  }, [entries, contextWindow, locale])
  const timeline = useMemo(() => {
    void locale
    return overlayThreadTimeline(history, queuedCommands, toolInvocations, realtime.modelStream,
      realtime.toolStreams, generationFailures, activeAssistantOutput)
  },
  [history, queuedCommands, toolInvocations, realtime.modelStream, realtime.toolStreams, generationFailures, activeAssistantOutput, locale])
  // Footer 累计用量直接由全部 Entry 事实派生：不依赖对话消息、卡片 visible 或 TURN_END 投影，
  // compaction 等隐藏内容里真实发生的 usage 也一并进入累计。
  const branchUsage = useMemo(() => aggregateEntryUsage(entries), [entries])
  const eventHistory = useMemo(() => {
    void locale
    return scanDurableEntries(entries)
  }, [entries, locale])
  // Event 投影独立于 DialogueMessage：durable Entry 全类型 + 活跃 model/tool overlay。
  // useMemo 保证快照未变化时 events 引用稳定（Pane 的 selected/active 跟随 effect 依赖它）。
  const events = useMemo(() => {
    void locale
    return overlayThreadEvents(eventHistory, {
      activeAssistantOutput,
      toolInvocations,
      generationFailures,
      modelStream: realtime.modelStream,
      toolStreams: realtime.toolStreams,
    })
  }, [eventHistory, generationFailures, activeAssistantOutput, realtime.modelStream, realtime.toolStreams, toolInvocations, locale])
  const working = !unavailable && isThreadWorking(thread, timeline)
  const bodyRef = useRef<HTMLDivElement>(null)
  // 根判定：执行根是 parentThreadId 为 null 的 Thread；未加载完成前为 null，控制区不暴露。
  const isRoot = thread == null ? null : thread.parentThreadId == null
  const queuedCustomMessages = useMemo(
    () => extractQueuedCustomMessages(queuedCommands),
    [queuedCommands],
  )

  return {
    threadId,
    sessionId,
    thread,
    bound,
    unavailable,
    isRoot,
    title: thread?.threadId || t('ai.chat.chatLabel'),
    timeline,
    events,
    contextWindow,
    branchUsage,
    working,
    entries,
    messagesLoading: snapshotQuery.isLoading,
    messagesError: unavailable ? snapshotSyncErrorValue : snapshotQuery.error ?? snapshotSyncErrorValue,
    retrySnapshotSync,
    bodyRef,
    queuedCommands,
    queuedCustomMessages,
    stopReceipts,
    unconfirmedExecutions,
    activeAssistantOutput,
    toolInvocations,
    generationFailures,
    jobs: snapshotQuery.data?.jobs ?? [],
    snapshotQuery,
  }
}
