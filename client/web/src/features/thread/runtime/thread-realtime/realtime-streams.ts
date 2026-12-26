import type { RealtimeFrameScheduler } from '@/features/thread/runtime/thread-realtime/realtime-frame-scheduler'
import {
  isRealtimeModelDeltaGap,
  mergeRealtimeModelStreamAfterCheckpoint,
  mergeSnapshotToolCalls,
  parseRealtimeModelCheckpoint,
  parseRealtimeModelDelta,
  reduceRealtimeModelStream,
  snapshotModelStream,
  isFailedGeneration,
  type RealtimeModelStream,
} from '@/features/thread/runtime/thread-realtime/model-stream'
import {
  isRealtimeToolStreamActive,
  parseRealtimeToolPartial,
  reduceRealtimeToolStream,
  snapshotToolStream,
  type RealtimeToolStream,
} from '@/features/thread/runtime/thread-realtime/tool-stream'
import { isProcessOutputPartial } from '@/features/thread/runtime/thread-realtime/process-output-stream'
import {
  TOOL_PARTIAL_SEEN_EVENT_ID_LIMIT,
  bufferModelDelta,
  createModelRecovery,
  dropBufferedThrough,
  hasVisibleModelOverlay,
  isActiveModelGeneration,
  type ModelRecovery,
} from '@/features/thread/runtime/thread-realtime/model-recovery'
import {
  sameModelStreamNullable,
  sameToolStream,
  sameToolStreamMap,
} from '@/features/thread/runtime/thread-realtime/stream-equality'
import type {
  HarnessActiveAssistantOutputDTO,
  HarnessGenerationFailureDTO,
  ToolInvocationDTO,
} from '@/shared/api/generated/contracts'

type Ref<T> = { current: T }

/**
 * Realtime overlay 的可变上下文：refs 是 overlay 的同步事实源（事件处理与 snapshot 对账
 * 都在 React commit 之外读写），state setter 只负责把 ref 发布给渲染。
 */
export interface RealtimeStreamContext {
  threadId: string
  scheduler: RealtimeFrameScheduler
  modelStreamRef: Ref<RealtimeModelStream | null>
  /** 最近一次已发布给 React 渲染态的 model overlay，供对账察觉未决帧而无需依赖 state。 */
  publishedModelStreamRef: Ref<RealtimeModelStream | null>
  /**
   * 已发布的 tool overlay 快照，按 ToolInvocation id 索引。
   *
   * 不变量：这个 Map 是不可变快照——每次变化都替换为新的 Map，绝不原地 set/delete。
   * 对账用 sameToolStreamMap 判断是否需要发布，而 ref 与已发布 state 在发布后指向同一个
   * Map：同一对象与自身比较必然相等，原地修改会让变更被判为“未变化”而抑制发布，
   * 下游 timeline/events 的 useMemo 也会因引用不变而跳过重算。
   */
  toolStreamsRef: Ref<Map<string, RealtimeToolStream>>
  /** 最近一次已发布给 React 渲染态的 tool overlay，供对账察觉未决帧而无需依赖 state。 */
  publishedToolStreamsRef: Ref<ReadonlyMap<string, RealtimeToolStream>>
  snapshotModelStreamRef: Ref<RealtimeModelStream | null>
  activeOutputRef: Ref<HarnessActiveAssistantOutputDTO | null>
  toolInvocationsRef: Ref<ToolInvocationDTO[]>
  generationFailuresRef: Ref<readonly HarnessGenerationFailureDTO[]>
  modelRecoveryRef: Ref<ModelRecovery | null>
  toolPartialSeenEventIdsRef: Ref<Map<string, Set<string>>>
  clearModelRecovery: () => void
}

/** lossy realtime 事件的外部动作：snapshot 回读与 catchup 请求。 */
export interface RealtimeEventDeps {
  refetchSnapshot: () => Promise<void>
  requestCatchup: (threadId: string, invocationId: string, attempt: number, force?: boolean) => void
}


/** 持久化 snapshot 到达后对账 model/tool overlay：终态投影取代 lossy 增量。 */
export function reconcileSnapshotStreams(
  ctx: RealtimeStreamContext,
  input: {
    activeAssistantOutput: HarnessActiveAssistantOutputDTO | null
    toolInvocations: ToolInvocationDTO[]
    generationFailures: readonly HarnessGenerationFailureDTO[]
    publishModelStream: (stream: RealtimeModelStream | null) => void
    publishToolStreams: (streams: ReadonlyMap<string, RealtimeToolStream>) => void
  },
): void {
  const {
    threadId, scheduler, modelStreamRef, publishedModelStreamRef, toolStreamsRef,
    publishedToolStreamsRef, snapshotModelStreamRef, activeOutputRef,
    toolInvocationsRef, generationFailuresRef, modelRecoveryRef, toolPartialSeenEventIdsRef,
    clearModelRecovery,
  } = ctx
  const {
    activeAssistantOutput, toolInvocations, generationFailures,
    publishModelStream, publishToolStreams,
  } = input
  activeOutputRef.current = activeAssistantOutput
  toolInvocationsRef.current = toolInvocations
  generationFailuresRef.current = generationFailures
  const current = modelStreamRef.current
  const snapshot = snapshotModelStream(threadId, activeAssistantOutput, current)
  snapshotModelStreamRef.current = snapshot
  const attemptFailed =
    activeAssistantOutput != null
    && isFailedGeneration(
      activeAssistantOutput.generationId,
      activeAssistantOutput.attempt,
      generationFailures,
    )
  if (attemptFailed) {
    clearModelRecovery()
  }
  let next = current
  if (snapshot == null) {
    clearModelRecovery()
    next = null
  } else if (snapshot.status !== 'streaming') {
    // 持久正文/错误替换旧流；尚未物化的成功快照只桥接同一 attempt 的工具草稿。
    // 期间事件处理器仍拒绝迟到的 delta。
    clearModelRecovery()
    next = snapshot
  } else {
    const recovery = modelRecoveryRef.current
    if (
      !attemptFailed
      && recovery != null
      && recovery.threadId === snapshot.threadId
      && recovery.invocationId === snapshot.invocationId
      && recovery.attempt === snapshot.attempt
    ) {
      // checkpoint 响应竞态：以 snapshot 为基线顺序拼接在途缓冲的后缀，
      // 快照落后时保留已显示 overlay，绝不回退或跳过缺口。
      const target = recovery.pendingCheckpointSequence
        ?? Math.max(0, recovery.firstGapSequence - 1)
      const merged = mergeRealtimeModelStreamAfterCheckpoint(
        snapshot,
        current,
        [...recovery.buffered.values()],
        target,
      )
      next = hasVisibleModelOverlay(merged.stream) ? merged.stream : null
      dropBufferedThrough(recovery, next?.sequence ?? 0)
      const checkpointCovered = merged.stream.sequence >= target
      const suffixComplete = merged.missingSequence == null
      const overflowCovered =
        !recovery.overflowed || merged.stream.sequence >= recovery.highestObservedSequence
      if (checkpointCovered && suffixComplete && overflowCovered) {
        clearModelRecovery()
      } else {
        // 该 checkpoint 仍不足（或 snapshot 暂时落后）：保持 gap，等下一周期
        // checkpoint/终态/attempt 切换；不重复拉旧 snapshot，也不自动重试。
        recovery.pendingCheckpointSequence = null
        if (recovery.overflowed) {
          // 已丢弃的 suffix 只能由覆盖最高已观察 sequence 的 checkpoint 恢复。
          recovery.firstGapSequence = Math.max(
            recovery.firstGapSequence,
            recovery.highestObservedSequence + 1,
          )
        } else if (
          merged.missingSequence != null
          && merged.missingSequence > recovery.firstGapSequence - 1
        ) {
          // 只把缺口阈值向后推；首次跳号 current=2 / observed=5 的阈值仍是
          // firstGapSequence=5 => checkpoint>=4，绝不能弱化成 missing=3 => 2。
          recovery.firstGapSequence = merged.missingSequence + 1
        }
        recovery.requested = true
      }
    } else {
      if (recovery != null) {
        clearModelRecovery()
      }
      if (
        current == null
        || current.threadId !== snapshot.threadId
        || current.invocationId !== snapshot.invocationId
        || current.attempt !== snapshot.attempt
        || snapshot.sequence >= current.sequence
      ) {
        const hasVisibleOverlay =
          snapshot.sequence > 0
          || Boolean(snapshot.text)
          || Boolean(snapshot.thinking)
          || snapshot.toolCalls.length > 0
          || (
            current != null
            && current.threadId === snapshot.threadId
            && current.invocationId === snapshot.invocationId
            && current.attempt === snapshot.attempt
            && current.toolCalls.length > 0
          )
        next = hasVisibleOverlay
          ? mergeSnapshotToolCalls(snapshot, current)
          : null
      }
    }
  }
  const modelStreamDirty =
    !sameModelStreamNullable(publishedModelStreamRef.current, next)
    || !sameModelStreamNullable(modelStreamRef.current, next)
  if (modelStreamDirty) {
    modelStreamRef.current = next
    publishModelStream(next)
    scheduler.cancelModel()
  }

  // 用持久化 snapshot 对账 tool overlay。ToolResult Entry 写入与 invocation 删除
  // 在同一事务原子提交：invocation 仍存在时，终态 result/error 以完整形式
  // 投影并取代部分片段；invocation 从 snapshot 消失时才删除流。RUNNING 的
  // invocation 保留同 attempt 的部分内容。仅在确实发生增删改时才克隆新 Map。
  const currentStreams = toolStreamsRef.current
  let nextStreams: Map<string, RealtimeToolStream> | null = null
  const ensureMutableStreams = () => {
    if (nextStreams == null) {
      nextStreams = new Map(currentStreams)
    }
    return nextStreams
  }
  const activeIds = new Set<string>()
  for (const invocation of toolInvocations) {
    activeIds.add(invocation.id)
    const existing = (nextStreams ?? currentStreams).get(invocation.id)
    if (invocation.result != null || invocation.error != null) {
      // 持久化终态投影优先于部分片段。
      const seeded = snapshotToolStream(invocation, threadId)!
      if (existing == null || !sameToolStream(existing, seeded)) {
        ensureMutableStreams().set(invocation.id, seeded)
      }
    } else if (existing == null) {
      ensureMutableStreams().set(invocation.id, snapshotToolStream(invocation, threadId)!)
    } else if (!isRealtimeToolStreamActive(existing, invocation)) {
      ensureMutableStreams().delete(invocation.id)
    }
  }
  for (const key of currentStreams.keys()) {
    if (!activeIds.has(key)) {
      ensureMutableStreams().delete(key)
    }
  }
  const streams = nextStreams ?? currentStreams
  // 已见 eventId 只作用于活跃的同 attempt invocation：attempt
  // 变化、终态 snapshot 和消失的 invocation 都会淘汰它们。
  const currentSeen = toolPartialSeenEventIdsRef.current
  if (currentSeen.size > 0) {
    const activeSeenKeys = new Set<string>()
    for (const invocation of toolInvocations) {
      if (invocation.result == null && invocation.error == null) {
        activeSeenKeys.add(`${threadId}:${invocation.id}:${invocation.attempt}`)
      }
    }
    let nextSeen: Map<string, Set<string>> | null = null
    for (const key of currentSeen.keys()) {
      if (!activeSeenKeys.has(key)) {
        if (nextSeen == null) {
          nextSeen = new Map(currentSeen)
        }
        nextSeen.delete(key)
      }
    }
    if (nextSeen != null) {
      toolPartialSeenEventIdsRef.current = nextSeen
    }
  }
  // 检查已发布渲染态或 ref 是否需要对账更新。若有更新则立即同步发布并解除 tool 脏标记，
  // 避免 snapshot 对账与未决帧之间丢失 partial。
  const toolStreamsDirty =
    !sameToolStreamMap(publishedToolStreamsRef.current, streams)
    || !sameToolStreamMap(currentStreams, streams)
  if (toolStreamsDirty) {
    toolStreamsRef.current = streams
    publishToolStreams(streams)
    scheduler.cancelTool()
  }
}

/**
 * 处理一条 lossy realtime 事件（MODEL_CHECKPOINT / MODEL_DELTA / TOOL_PARTIAL）：
 * 只更新瞬态 overlay 与恢复状态机，绝不写入持久事实。
 */
export function createRealtimeEventHandler(
  ctx: RealtimeStreamContext,
  deps: RealtimeEventDeps,
): (data: unknown) => void {
  return (data: unknown) => {
    if (handleModelCheckpoint(ctx, deps, data)) {
      return
    }
    if (handleModelDelta(ctx, deps, data)) {
      return
    }
    handleToolPartial(ctx, data)
  }
}

/** MODEL_CHECKPOINT：推进恢复水位并按需单飞回读 snapshot。命中该事件类型时返回 true。 */
function handleModelCheckpoint(
  ctx: RealtimeStreamContext,
  deps: RealtimeEventDeps,
  data: unknown,
): boolean {
  const { threadId, modelStreamRef, snapshotModelStreamRef, activeOutputRef,
    generationFailuresRef, modelRecoveryRef, clearModelRecovery } = ctx
  const checkpoint = parseRealtimeModelCheckpoint(data)
  if (checkpoint == null || checkpoint.threadId !== threadId) {
    return false
  }
  const durable = activeOutputRef.current
  if (
    !isActiveModelGeneration(
      durable,
      checkpoint.invocationId,
      checkpoint.attempt,
      generationFailuresRef.current,
    )
  ) {
    return true
  }
  const current =
    modelStreamRef.current
    ?? snapshotModelStreamRef.current
    ?? snapshotModelStream(threadId, durable)
  const visibleSequence = current?.sequence ?? 0
  let recovery = modelRecoveryRef.current
  if (
    recovery != null
    && (
      recovery.invocationId !== checkpoint.invocationId
      || recovery.attempt !== checkpoint.attempt
    )
  ) {
    clearModelRecovery()
    recovery = null
  }
  if (recovery == null && checkpoint.sequence <= visibleSequence) {
    // 连续 delta overlay 已完整覆盖该 durable 水位（例如周期 checkpoint 仍
    // 停在已显示的 sequence）：无需创建恢复 episode，也无需无意义回读。
    return true
  }
  const requiredSequence =
    recovery != null
      ? Math.max(0, recovery.firstGapSequence - 1)
      : visibleSequence
  if (checkpoint.sequence < requiredSequence) {
    // 尚未覆盖缺口（例如仅重复了已见的 durable 水位）：等待下一周期。
    return true
  }
  if (recovery == null) {
    recovery = createModelRecovery(
      threadId,
      checkpoint.invocationId,
      checkpoint.attempt,
      visibleSequence + 1,
    )
    modelRecoveryRef.current = recovery
  }
  recovery.requested = true
  recovery.pendingCheckpointSequence = Math.max(
    recovery.pendingCheckpointSequence ?? 0,
    checkpoint.sequence,
  )
  // 真正的单飞锁是 refreshInFlight；pendingCheckpointSequence 只记录等待
  // snapshot 覆盖的水位。promise settled 后立即释放锁，不依赖 props 变化；
  // 同 sequence 的下一 checkpoint 事件也可再次触发（非自动重试）。
  if (!recovery.refreshInFlight) {
    recovery.refreshInFlight = true
    // 仅在 checkpoint 覆盖缺口/推进水位时回读一次；快照仍落后就等下一周期，
    // 不循环拉取旧 snapshot。旧 recovery/thread/attempt 的 settle 不得
    // 清掉新 recovery 的在途状态。
    void deps.refetchSnapshot()
      .catch(() => undefined)
      .finally(() => {
        if (modelRecoveryRef.current === recovery) {
          recovery.refreshInFlight = false
        }
      })
  }
  return true
}

/** MODEL_DELTA：缺口期间入有界缓冲并请求 catchup，否则直接推进 overlay。 */
function handleModelDelta(
  ctx: RealtimeStreamContext,
  deps: RealtimeEventDeps,
  data: unknown,
): boolean {
  const { threadId, scheduler, modelStreamRef, snapshotModelStreamRef, activeOutputRef,
    generationFailuresRef, modelRecoveryRef, clearModelRecovery } = ctx
  const delta = parseRealtimeModelDelta(data)
  if (delta == null || delta.threadId !== threadId) {
    return false
  }
  // 持久化终态 fence：终态 activeAssistantOutput（resultEntryId 已挂接或
  // SUCCEEDED/FAILED/CANCELLED/BLOCKED）拒绝所有迟到的 MODEL_DELTA。冻结的
  // typed overlay 在 Entry 到达前保持可见，但终态输出永远不会再追加。
  const durable = activeOutputRef.current
  if (
    !isActiveModelGeneration(
      durable,
      delta.invocationId,
      delta.attempt,
      generationFailuresRef.current,
    )
  ) {
    return true
  }
  const current = modelStreamRef.current
  const base =
    current != null
    && current.invocationId === delta.invocationId
    && current.attempt === delta.attempt
      ? current
      : (snapshotModelStreamRef.current ?? snapshotModelStream(threadId, durable))
  if (base == null) {
    return true
  }
  let recovery = modelRecoveryRef.current
  if (
    recovery != null
    && (
      recovery.invocationId !== delta.invocationId
      || recovery.attempt !== delta.attempt
    )
  ) {
    clearModelRecovery()
    recovery = null
  }
  if (recovery == null && isRealtimeModelDeltaGap(base, delta)) {
    recovery = createModelRecovery(
      threadId,
      delta.invocationId,
      delta.attempt,
      delta.sequence,
    )
    modelRecoveryRef.current = recovery
  }
  if (recovery != null) {
    // gap 或 checkpoint 在途期间到达的 delta 一律按 sequence 入有界 suffix
    // 缓冲；snapshot 基线到达后再顺序拼接，绝不把缺口后的片段直接显示。
    bufferModelDelta(recovery, delta)
    if (!recovery.requested) {
      recovery.requested = true
      deps.requestCatchup(threadId, delta.invocationId, delta.attempt)
    }
    return true
  }
  const next = reduceRealtimeModelStream(base, delta)
  modelStreamRef.current = next
  scheduler.notifyModelDirty()
  return true
}

/** TOOL_PARTIAL：snapshot 仍活跃的 invocation 才聚合，普通 partial 按 eventId 去重。 */
function handleToolPartial(ctx: RealtimeStreamContext, data: unknown): void {
  const { threadId, scheduler, toolStreamsRef, toolInvocationsRef, toolPartialSeenEventIdsRef } = ctx
  const partial = parseRealtimeToolPartial(data)
  if (partial == null || partial.threadId !== threadId) {
    return
  }
  // Snapshot 优先：只有 invocation 在持久化 snapshot 中仍然活跃时
  // （同 attempt、无终态 result/error）才聚合 partial。一旦终态
  // result/error 成为权威（ToolResult Entry 与 invocation 删除原子
  // 提交：Entry 落地即 invocation 消失），迟到的或重复的 lossy realtime partial
  // 绝不能追加到完整的终态投影上。
  const invocation = toolInvocationsRef.current.find(
    (item) => item.id === partial.invocationId,
  )
  if (
    invocation == null
    || invocation.attempt !== partial.attempt
    || invocation.result != null
    || invocation.error != null
  ) {
    return
  }
  const isProcessOutput = isProcessOutputPartial(partial.payload)
  if (!isProcessOutput) {
    // 事件 identity 去重 fence：只有普通非 process.output 的 partial 以生产端 eventId
    // 去重；process.output 依赖 offset 严格去重，不进入这里。
    const seenKey = `${threadId}:${partial.invocationId}:${partial.attempt}`
    let seenEventIds = toolPartialSeenEventIdsRef.current.get(seenKey)
    if (seenEventIds == null) {
      seenEventIds = new Set()
      toolPartialSeenEventIdsRef.current.set(seenKey, seenEventIds)
    }
    if (seenEventIds.has(partial.eventId)) {
      return
    }
    if (seenEventIds.size >= TOOL_PARTIAL_SEEN_EVENT_ID_LIMIT) {
      const oldest = seenEventIds.values().next().value
      if (oldest !== undefined) {
        seenEventIds.delete(oldest)
      }
    }
    seenEventIds.add(partial.eventId)
  }
  // 不变量：toolStreamsRef 里的 Map 是不可变快照，聚合永远产生新 Map。
  // ref 与已发布 state 在发布后指向同一个 Map，而 sameToolStreamMap 比较（含同一对象与
  // 自身的比较）无法察觉原地修改——原地 set 会把变更当成“未变化”，不再发布新 state。
  const streams = toolStreamsRef.current
  const current = streams.get(partial.invocationId) ?? null
  const next = reduceRealtimeToolStream(current, partial)
  if (next !== current) {
    const updated = new Map(streams)
    updated.set(partial.invocationId, next)
    toolStreamsRef.current = updated
    scheduler.notifyToolDirty()
  }
}
