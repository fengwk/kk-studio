import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { useAccount } from '@/features/account/account-context'
import {
  branchDraftFromThread,
  branchDraftsEqual,
  executionForAgent,
  projectPendingTarget,
  type BranchDraft,
} from '@/features/thread/thread-settings'
import {
  buildMessageBatchPlan,
  type CommandBatchPlan,
} from '@/features/thread/thread-commands-plan'
import type { ComposerPart } from '@/features/thread/composer/composer-parts'
import type { ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import {
  useAgentThreadController,
} from '@/features/thread/runtime/controllers/useAgentThreadController'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { ApiError, request } from '@/shared/api/client'
import { agentSelectOptions } from '@/shared/lib/agent-groups'
import { agentService } from '@/shared/api/agent-service'
import { harnessService, type HarnessThreadTurnRequest } from '@/shared/api/harness-service'
import { errorDetailMessage } from '@/shared/lib/user-facing-error'
import { translate, useI18n } from '@/shared/i18n'
import { compareDecimalVersions } from '@/features/thread/runtime/controllers/bound-branch-settings-overlay'
import type { ConflictPresentation } from '@/shared/conflict/conflict-presenter'
import type { HarnessModelOverrideDTO, HarnessThreadDTO } from '@/shared/api/generated/contracts'

/**
 * 面板本地 branch draft：从持久化的 Thread snapshot 初始化，面板本地编辑，
 * 与下一条 message batch 一起原子应用。base 跟随 snapshot；queued SET_*
 * command 投影 effective base，避免连续发送时重复携带在途中的 settings。
 *
 * state 携带其所属 threadId：重绑后、reset effect 与新 snapshot 到达之前，
 * 旧 state 不会通过任何返回值或 batch 构建器泄漏到新 Thread。
 */
interface BoundBranchState {
  threadId: string
  headEntryId: string
  base: BranchDraft
  draft: BranchDraft
  selectedAgentId?: string
  modelOverride?: HarnessModelOverrideDTO
}

/** 请求失败时把原始错误映射为可读 message（与 controller 同风格）。 */
function errorMessage(error: unknown): string {
  return errorDetailMessage(error) ?? translate('ai.runtime.action.updateYoloFailed')
}

/**
 * 绑定 Thread 面板的共享编排（Bound Chat 与 Canvas Bound 同一事实源）：
 *
  * - `buildBatchRef` 转发 + `useAgentThreadController` 的循环桥接
 *   （submit handler 事件驱动地读取最新 batch 构建器）；
 * - branch base/draft 从 snapshot 初始化、thread 重绑重置，以及 queued SET_*
 *   pending projection 出的 effectiveBase；
  * - 通过 `buildMessageBatchPlan` 构建原子 thread command batch；
 * - Agent 和一次性开轮覆盖仅在本地编辑；覆盖随持久化发送请求移交，不写 Agent 配置；
 * - YOLO 走单字段策略控制面：写请求串行并合并快速连点（latest wins），
 *   重绑时以 generation 使旧 Thread 的迟到响应/错误整体失效。
 *
 * 重绑是 render-time fail-closed：只有 branch state 与 controller snapshot 都
 * 属于当前 `threadId` 时，才返回 draft/effectiveBase 并允许 build batch；否则
 * 全部为 null（调用方的 composer disabled 门控生效），旧 Thread 的 draft 绝不
 * 会被发送到新 Thread。
 *
 * 场景差异（命令、交互面板、通知、focus、thread/history/new/rebind 门控）只保留
 * 在调用组件中。
 */
export function useBoundBranchPanel({
  threadId: explicitThreadId,
  initialParts = [],
  projection,
  spaceId,
  environmentId = null,
}: {
  spaceId: string
  threadId?: string
  initialParts?: ComposerPart[]
  projection: ThreadProjection
  environmentId?: string | null
}) {
  const threadId = explicitThreadId ?? projection.threadId
  const [branchState, setBranchState] = useState<BoundBranchState | null>(null)
  const [yoloError, setYoloError] = useState<string | null>(null)
  const [yoloPending, setYoloPending] = useState(false)
  const [settingsError, setSettingsError] = useState<string | null>(null)
  const [settingsConflict, setSettingsConflict] = useState<ConflictPresentation | null>(null)
  const boundThreadIdRef = useRef<string | null>(null)
  const { user } = useAccount()
  const agentIdentities = useQuery({
    queryKey: ['thread-agent-identities', user?.id],
    queryFn: () => agentService.listAgents(),
    enabled: user != null,
  })
  const { t } = useI18n()
  const spaceAgents = useQuery({
    queryKey: chatSpaceKeys.agents(spaceId),
    queryFn: ({ signal }) => request('GET /api/chat-spaces/{spaceId}/agents', { path: { spaceId } }, { signal }),
    enabled: user != null,
  })
  const environments = useQuery({
    queryKey: [...chatSpaceKeys.space(spaceId), 'environments'],
    queryFn: ({ signal }) => request(
      'GET /api/chat-spaces/{spaceId}/environments', { path: { spaceId } }, { signal },
    ),
    enabled: user != null,
  })
  const agents = useMemo(() => {
    const own = agentIdentities.data ?? []
    const ownIds = new Set(own.map(({ id }) => id))
    return [
      ...own.map(agent => ({ ...agent, owned: true })),
      ...(spaceAgents.data ?? []).filter(({ id }) => !ownIds.has(id))
        .map(agent => ({ ...agent, owned: agent.ownerId === user?.id })),
    ]
  }, [agentIdentities.data, spaceAgents.data, user?.id])
  // YOLO 直接控制面的权威 Thread 状态（version + yolo policy）：来自 /yolo 成功
  // 响应，或非回退的 snapshot。后续每次 CAS 都基于它，而不是可能滞后的
  // controller snapshot —— 连续切换不会因 version 过期而互相踩踏。
  const authoritativeThreadRef = useRef<HarnessThreadDTO | null>(null)
  // 串行并合并快速连点：yoloPendingRef 只保留最新用户意图；每个写请求开始时读取
  // 最新权威 version，上一次响应返回后再发下一次，latest wins。
  const yoloPendingRef = useRef<{ enabled: boolean; turnId: string | null } | null>(null)
  const yoloDrainingRef = useRef(false)
  // YOLO 更新 generation：每次重新绑定到另一个 Thread 时递增，使旧 Thread 的迟到
  // 成功/失败都无法污染新面板（不改 draft、不设 yoloError）。
  const yoloGenerationRef = useRef(0)
  const activeTurnIdRef = useRef<string | null>(null)
  activeTurnIdRef.current = projection.snapshotQuery.data?.activeTurnId ?? null
  // 每次 render 同步当前 Thread 与 draft，供事件处理读取最新值。
  const draftRef = useRef<BranchDraft | null>(null)

  // 重新绑定到另一个 Thread 时清空面板本地 draft，并从新 snapshot 重新初始化
  //（controller 也会重置其 stop/decision replay 状态）。Interaction/错误/确认等
  // 其它本地状态由调用组件在 threadId 变化时自行重置。render-time fail-closed
  // 已保证重绑 render 不暴露旧值，此 effect 仅尽快释放旧 state。
  useEffect(() => {
    if (boundThreadIdRef.current === threadId) {
      return
    }
    boundThreadIdRef.current = threadId
    // 使旧 Thread 的在途 YOLO 请求失效，并丢弃陈旧权威 version。
    yoloGenerationRef.current += 1
    authoritativeThreadRef.current = null
    yoloPendingRef.current = null
    setBranchState(null)
    setYoloError(null)
    setYoloPending(false)
    setSettingsError(null)
    setSettingsConflict(null)
  }, [threadId])

  // 从 Thread snapshot 初始化；head 移动时 draft 跟随该 head 的记录设置，同一 head 更新保留本地编辑。
  // 只接受属于当前 threadId 的快照：重绑后新 snapshot 未到达前不初始化；
  // version 回退的迟到 snapshot 被整体忽略（不改 base、不降权威 version）。
  useEffect(() => {
    const thread = projection.thread
    if (!thread || thread.threadId !== threadId) {
      return
    }
    if (!adoptAuthoritative(thread)) {
      return
    }
    setBranchState((current) => {
      const snapshotDraft = branchDraftFromThread(thread)
      if (current == null || current.threadId !== threadId) {
        return {
          threadId,
          headEntryId: thread.headEntryId,
          base: snapshotDraft,
          draft: projectPendingTarget(snapshotDraft, projection.queuedCommands),
        }
      }
      const headChanged = current.headEntryId !== thread.headEntryId
      const hasPendingYolo = yoloDrainingRef.current || yoloPendingRef.current != null
      const selectedAgentStillMatches = agents.find(({ id }) => id === current.selectedAgentId)?.name
        === snapshotDraft.agentName
      return {
        ...current,
        headEntryId: thread.headEntryId,
        base: snapshotDraft,
        draft: headChanged
          ? {
              ...projectPendingTarget(snapshotDraft, projection.queuedCommands),
              ...(hasPendingYolo ? { yoloEnabled: current.draft.yoloEnabled } : {}),
            }
          : hasPendingYolo
            ? current.draft
            : { ...current.draft, yoloEnabled: snapshotDraft.yoloEnabled },
        ...(headChanged ? { modelOverride: undefined } : {}),
        ...(headChanged && !selectedAgentStillMatches ? { selectedAgentId: undefined } : {}),
      }
    })
  }, [agents, projection.queuedCommands, projection.thread, threadId])

  // render-time fail-closed：state 与 snapshot 必须都属于当前 threadId。
  const boundThread = projection.thread?.threadId === threadId ? projection.thread : null
  const boundBranchState = branchState?.threadId === threadId ? branchState : null
  useEffect(() => {
    draftRef.current = boundBranchState?.draft ?? null
  }, [boundBranchState])

  const queuedForProjection = projection.queuedCommands

  const effectiveBase = useMemo(
    () => (boundBranchState == null || boundThread == null
      ? null
      : projectPendingTarget(boundBranchState.base, [...queuedForProjection])),
    [boundBranchState, boundThread, queuedForProjection],
  )

  const matchingAgents = agents.filter(({ name }) => name === boundBranchState?.draft.agentName)
  const selectedAgent = boundBranchState?.selectedAgentId
    ? agents.find(({ id }) => id === boundBranchState.selectedAgentId)
    : matchingAgents.length === 1 ? matchingAgents[0] : undefined
  const selectedAgentId = selectedAgent?.id
  const overrideType = selectedAgent?.owned
    ? selectedAgent.driver === 'builtin' ? 'BUILTIN' : selectedAgent.driver === 'local' ? 'LOCAL' : undefined
    : undefined
  const overrideDraft = boundBranchState?.modelOverride
  const modelOverride = overrideDraft?.type === overrideType ? overrideDraft : undefined

  const clearModelOverride = useCallback((override: HarnessModelOverrideDTO) => {
    setBranchState(current => current?.threadId === threadId && current.modelOverride === override
      ? { ...current, modelOverride: undefined } : current)
  }, [threadId])

  useEffect(() => {
    if (overrideDraft && !modelOverride) clearModelOverride(overrideDraft)
  }, [overrideDraft, modelOverride, clearModelOverride])

  function onMessageStaged(request: HarnessThreadTurnRequest) {
    if (!('turnId' in request) && overrideDraft) clearModelOverride(overrideDraft)
  }

  const buildBatch = useCallback(
    (parts: ComposerPart[]): CommandBatchPlan | null => {
      if (boundThread == null || boundBranchState == null) {
        return null
      }
      const activeTurnId = activeTurnIdRef.current
      if (boundThread.status !== 'IDLE' && (!activeTurnId || boundThread.executionControl === 'STOPPED' || boundThread.status === 'EXIT_PENDING')) return null
      if (!selectedAgentId && !activeTurnId) return null
      return buildMessageBatchPlan({
        thread: boundThread,
        draft: boundBranchState.draft,
        parts,
        agentId: selectedAgentId,
        activeTurnId,
        modelOverride,
      })
    },
    [selectedAgentId, boundBranchState, boundThread, modelOverride],
  )
  const controller = useAgentThreadController(
    projection,
    initialParts,
    buildBatch,
    onMessageStaged,
  )

  const dirty =
    boundBranchState != null
    && boundThread != null
    && effectiveBase != null
    && (modelOverride != null || !branchDraftsEqual(effectiveBase, boundBranchState.draft))

  // 待生效：仍有 SET_* 命令排队（服务器已回读或本地 overlay 尚未回读）。
  const settingsPending = queuedForProjection.some((command) =>
    command.state === 'QUEUED' && command.type.startsWith('SET_'))
  const settingsStatus: 'draft' | 'pending' | null =
    boundBranchState == null || boundThread == null
      ? null
      : settingsPending
        ? 'pending'
        : dirty
          ? 'draft'
          : null

  /**
   * 同步更新本地 draft 的 state 与 ref 镜像：同一批次内连续选择（setState 尚未提交）也能
   * 看到彼此的结果，绝不会用渲染闭包里的旧值互相覆盖。
   */
  function applyDraft(next: BranchDraft) {
    draftRef.current = next
    setBranchState((current) =>
      current == null || current.threadId !== threadId
        ? current
        : { ...current, draft: next },
    )
  }

  function editDraft(patch: Partial<BranchDraft>) {
    const current = draftRef.current
    if (current == null) {
      return
    }
    applyDraft({ ...current, ...patch })
  }

  /**
   * 尝试接受一个新的权威 Thread 快照：只接受同线程且不使 version 回退的值
   * （精确十进制比较），避免迟到的 /yolo 前 snapshot 覆盖已确认的新 version。
   * 返回是否被采纳；调用方在拒绝时应整体忽略该 snapshot，避免用回退值改写 base。
   */
  function adoptAuthoritative(thread: HarnessThreadDTO): boolean {
    const current = authoritativeThreadRef.current
    if (
      current != null
      && current.threadId === thread.threadId
      && compareDecimalVersions(thread.version, current.version) < 0
    ) {
      return false
    }
    authoritativeThreadRef.current = thread
    return true
  }

  /**
   * 切换 Thread YOLO runtime policy：乐观更新 draft 后入队直接控制面写（PUT
   * /yolo）。写请求串行执行并合并快速连点，latest wins。成功后只采纳不回退的
   * 权威 Thread，并把 base 与 draft 对齐该最新值；较旧响应不覆盖新 SSE。
   * 失败则把 draft 回滚到 base 值并暴露 yoloError。绝不生成 SET_YOLO command。
   */
  function setYoloEnabled(enabled: boolean) {
    if (boundBranchState == null || boundThread == null) {
      return
    }
    const turnId = activeTurnIdRef.current
    if (!turnId && boundThread.status !== 'IDLE') {
      return
    }
    setYoloError(null)
    editDraft({ yoloEnabled: enabled })
    yoloPendingRef.current = { enabled, turnId }
    setYoloPending(true)
    void drainYolo()
  }

  /** 串行执行 YOLO 写：同一时刻至多一个在途请求，快速连点合并到最新目标。 */
  async function drainYolo() {
    if (yoloDrainingRef.current) {
      return
    }
    yoloDrainingRef.current = true
    try {
      while (yoloPendingRef.current != null) {
        const generation = yoloGenerationRef.current
        const target = yoloPendingRef.current
        yoloPendingRef.current = null
        const authoritative = authoritativeThreadRef.current
        if (authoritative == null || authoritative.threadId !== boundThreadIdRef.current) {
          // 重绑后缺乏新 Thread 的权威快照：丢弃这次尝试；新绑定后的
          // setYoloEnabled 会以新 generation 重新入队。
          continue
        }
        await writeYolo(generation, authoritative, target.enabled, target.turnId)
      }
    } finally {
      yoloDrainingRef.current = false
      setYoloPending(false)
    }
  }

  /** 发出单次 YOLO 写；任何迟到（旧 Thread / 旧 generation）结果都静默丢弃。 */
  async function writeYolo(
    generation: number,
    authoritative: HarnessThreadDTO,
    enabled: boolean,
    turnId: string | null,
  ) {
    try {
      const updated = await harnessService.setThreadYolo(authoritative.threadId, {
        yoloEnabled: enabled,
        turnId,
      })
      if (
        generation !== yoloGenerationRef.current
        || updated.threadId !== boundThreadIdRef.current
      ) {
        return
      }
      adoptAuthoritative(updated)
      const accepted = authoritativeThreadRef.current
      if (accepted == null) {
        return
      }
      setYoloError(null)
      // 权威响应携带策略投影：根只可能是 ENABLE/DISABLE，本地 draft 需要的是生效布尔。
      const acceptedEnabled = accepted.yoloEnabled
      // 捕获成功时刻的排队意图：React 会延迟执行 setBranchState 回调，届时
      // pending 可能已被 drain 消费为 null，导致误判“无更新意图”而压掉乐观 draft。
      const hasNewerIntent = yoloPendingRef.current != null
      setBranchState((current) => {
        if (current == null || current.threadId !== threadId) {
          return current
        }
        // 排队意图时保留乐观 draft；base 恒跟随最新权威值。
        return {
          ...current,
          base: { ...current.base, yoloEnabled: acceptedEnabled },
          draft: hasNewerIntent
            ? current.draft
            : { ...current.draft, yoloEnabled: acceptedEnabled },
        }
      })
    } catch (error) {
      if (
        generation !== yoloGenerationRef.current
        || authoritative.threadId !== boundThreadIdRef.current
      ) {
        return
      }
      if (yoloPendingRef.current != null) {
        // 过期中间请求失败且已有更新意图在排队：不动 draft、不产生瞬时错误，
        // 交给后续请求出结果（latest wins）。
        return
      }
      setBranchState((current) =>
        current == null
          || current.threadId !== threadId
          || current.base.yoloEnabled === enabled
          ? current
          : { ...current, draft: { ...current.draft, yoloEnabled: current.base.yoloEnabled } },
      )
      setYoloError(error instanceof ApiError && error.status === 403
        ? translate('ai.runtime.permission.updateForbidden')
        : error instanceof ApiError && error.status === 409
          ? translate('ai.runtime.permission.updateConflict')
          : errorMessage(error))
    }
  }

  function selectModelOverride(override: HarnessModelOverrideDTO) {
    if (!selectedAgentId || overrideType !== override.type) return
    setBranchState(current => current?.threadId === threadId
      ? { ...current, selectedAgentId, modelOverride: override } : current)
  }

  /**
   * 用权威 Thread DTO 完整重载 base + draft（base === draft，干净）。用于
   * 接受外部刷新后的当前 Thread 快照（yolo 保留服务器值；settings 取自 DTO）。
   * 非当前 Thread 的 DTO 会被拒绝，绝不写入。
   */
  function resetDraftFromThread(thread: HarnessThreadDTO) {
    if (thread.threadId !== threadId) {
      return
    }
    adoptAuthoritative(thread)
    const snapshotDraft = branchDraftFromThread(thread)
    setBranchState({ threadId, headEntryId: thread.headEntryId, base: snapshotDraft, draft: snapshotDraft })
  }

  return {
    controller,
    branchState: boundBranchState,
    effectiveBase,
    draft: boundBranchState?.draft,
    dirty,
    settingsStatus,
    settingsError,
    dismissSettingsError: () => setSettingsError(null),
    settingsConflict,
    dismissSettingsConflict: () => setSettingsConflict(null),
    yoloError,
    dismissYoloError: () => setYoloError(null),
    yoloPending,
    conflict: settingsConflict,
    dismissConflict: () => setSettingsConflict(null),
    setYoloEnabled,
    selectModel: (model: { modelName: string; variant?: string | null }) => selectModelOverride({ type: 'BUILTIN', ...model }),
    selectLocalModel: (model: string, effort: string | null) => selectModelOverride({ type: 'LOCAL', model, effort }),
    modelOverride,
    selectAgent: (agentId: string) => {
      const agent = agents.find(({ id }) => id === agentId)
      if (!agent || !boundBranchState || agentId === selectedAgentId) return
      const draft = {
        ...boundBranchState.draft,
        agentName: agent.name,
        execution: executionForAgent(agent, projection.models),
      }
      draftRef.current = draft
      setBranchState((current) => current?.threadId === threadId
        ? { ...current, draft, selectedAgentId: agent.id, modelOverride: undefined } : current)
    },
    selectedAgent,
    agentOptionsLoaded: agentIdentities.isSuccess && (spaceId == null || spaceAgents.isSuccess),
    agentOptions: agentSelectOptions(
      agents.filter((agent) => {
        if (agent.driver !== 'local' || !environmentId) return true
        const bound = agent.environmentId ?? null
        if (!bound || bound === environmentId) return true
        return agent.id === selectedAgentId
      }),
      environments.data ?? [],
      {
        builtin: t('ai.catalog.group.builtin'),
        unavailable: t('ai.catalog.form.environmentUnavailable'),
        ownership: agent => t(agent.owned ? 'ai.runtime.draft.ownAgent' : 'ai.runtime.draft.sharedAgent'),
      },
    ).map(option => {
        const agent = agents.find(agent => agent.id === option.value)!
        const bound = agent.driver === 'local' ? agent.environmentId : null
        return {
          ...option,
          disabled: agent.driver === 'local' && Boolean(environmentId) && Boolean(bound) && bound !== environmentId,
        }
      }),
    resetDraftFromThread,
    buildBatch,
  }
}
