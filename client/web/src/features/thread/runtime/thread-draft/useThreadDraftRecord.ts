import { useEffect, useRef, useState, type Dispatch, type MutableRefObject, type SetStateAction } from 'react'
import { prependCancelledMessages } from '@/features/thread/runtime/state/cancelled-message-parts'
import type { BoundPendingMessage } from '@/features/thread/runtime/state/pending-request-store'
import {
  applyStopReceipt,
  loadThreadDraft,
  restoreThreadDraftParts,
  saveThreadDraftParts,
  type ThreadDraftRecord,
} from '@/features/thread/runtime/state/thread-draft-store'
import { hasMessageContent, partsKey, type ComposerPart } from '@/features/thread/composer/composer-parts'
import { persistDraftField } from '@/features/thread/runtime/thread-draft/draft-write-barrier'
import { translate, useI18n } from '@/shared/i18n'
import type { HarnessStoppedThreadReceiptDTO } from '@/shared/api/generated/contracts'

interface ThreadDraftRecordInput {
  userId: string
  threadId: string
  initialParts: ComposerPart[]
  boundThreadIdRef: MutableRefObject<string>
  bindingEpochRef: MutableRefObject<number>
  isStillBound: (originThreadId: string, originEpoch: number) => boolean
  stopReceipts: readonly HarnessStoppedThreadReceiptDTO[]
  setActionError: Dispatch<SetStateAction<string | null>>
}

/**
 * 绑定 Thread 的 Composer 草稿及其持久记录。
 *
 * 记录是权威：整份字段写入携带本 UI 已观察到的 Stop 恢复 generation，存储层据此拒绝陈旧覆盖写；Stop 回执经响应与快照两个通道投递，按
 * (threadId, stopRequestId) 原子幂等合并，同一回执不会重复回填，也不回退用户随后的编辑。所有异步收尾都先过「原 Thread + epoch」栅栏，旧
 * Thread 的晚期完成绝不改动新 Thread 的编辑区。
 */
export function useThreadDraftRecord({
  userId,
  threadId,
  initialParts,
  boundThreadIdRef,
  bindingEpochRef,
  isStillBound,
  stopReceipts,
  setActionError,
}: ThreadDraftRecordInput) {
  const { t } = useI18n()
  const [draft, setDraftState] = useState<ComposerPart[]>(() => initialParts)
  const draftRef = useRef<ComposerPart[]>(draft)
  // 每次用户编辑自增：回执合并完成时据此判断编辑区是否已被更新的输入取代。
  const draftRevisionRef = useRef(0)
  const submissionRef = useRef<{ key: string; revision: number; local: boolean } | null>(null)
  // 挂载时的初始草稿（面板当前一律传空）；重绑时用它清空，避免上一 Thread 的草稿泄漏。
  const initialPartsRef = useRef(initialParts)
  // Stop 响应与快照可交错到达；每次合并只能移除同一分支、同一请求的失败回执。
  const failedReceiptsRef = useRef(new Map<string, HarnessStoppedThreadReceiptDTO>())
  // 只记录编辑区实际采纳过的回执，同时用于重复投递去重和整稿写入的 generation 判定。
  const observedStopRequestIdsRef = useRef<readonly string[]>([])
  // 每个字段各自的「最新写入 token + 是否未落盘」：旧 completion 既不得把新编辑标成已保存，也不得清掉尚未落盘的编辑。
  const partsWriteRef = useRef({ token: 0, dirty: false })
  const attemptedReceiptSignatureRef = useRef<string | null>(null)
  const initializedThreadRef = useRef<string | null>(null)
  const [draftRestoreError, setDraftRestoreError] = useState<string | null>(null)
  const [writeConflict, setWriteConflict] = useState(false)

  useEffect(() => {
    const scopeKey = `${userId}:${threadId}`
    if (initializedThreadRef.current !== scopeKey) {
      initializedThreadRef.current = scopeKey

      // 重绑必须丢弃上一 Thread 的全部本地草稿状态与回执重试记录。
      draftRef.current = initialPartsRef.current
      setDraftState(initialPartsRef.current)
      draftRevisionRef.current = 0
      submissionRef.current = null
      failedReceiptsRef.current.clear()
      observedStopRequestIdsRef.current = []
      partsWriteRef.current = { token: 0, dirty: false }
      attemptedReceiptSignatureRef.current = null
      setDraftRestoreError(null)
      setWriteConflict(false)
    }

    // StrictMode 重放 effect 时第一次读取已被清理：即使身份未变也须重新读取。
    // 记录尚未到达前保留初始值，且绝不覆盖用户已经开始编辑的内容。
    let active = true
    void loadThreadDraft(userId, threadId)
      .then((record) => {
        if (!active || boundThreadIdRef.current !== threadId || record == null) {
          return
        }
        // 记录是权威：编辑区为空才采纳内容；用户先编辑过就保留用户输入。
        const adoptParts = draftRevisionRef.current === 0 && !hasMessageContent(draftRef.current)
        if (adoptParts) {
          submissionRef.current = record.submissionKey ? { key: record.submissionKey, revision: 0, local: false } : null
          draftRef.current = record.parts
          setDraftState(record.parts)
        }
        // generation 只有真的采纳了记录内容（或记录里该字段本就没有内容可丢、内容已与编辑区一致）时才推进：
        // 只推进 generation 而不采纳内容，会让后续整份写入把已恢复文本永久覆盖掉。
        const partsAccounted = adoptParts
          || !hasMessageContent(record.parts)
          || partsKey(record.parts) === partsKey(draftRef.current)
        if (partsAccounted) {
          observedStopRequestIdsRef.current = record.appliedStopRequestIds
          return
        }
        if (!partsAccounted) {
          partsWriteRef.current.dirty = true
        }
        if (record.appliedStopRequestIds.length > 0) {
          // 有已恢复内容没被采纳：保留原 generation 并提示，等待既有回执通道合并进编辑区。
          setWriteConflict(true)
        }
      })
      .catch(() => {
        if (active && boundThreadIdRef.current === threadId) {
          // 存储不可用必须可见：编辑区当前内容未必是该 Thread 的最新草稿。
          setActionError(translate('ai.runtime.action.draftLoadFailed'))
        }
      })
    return () => {
      active = false
    }
  }, [boundThreadIdRef, setActionError, threadId, userId])

  /** 编辑区是否存在未落盘的输入：存在时绝不拿记录覆盖编辑区。 */
  function hasUnsavedDraft(): boolean {
    return partsWriteRef.current.dirty
  }

  function persistParts(parts: ComposerPart[], submissionKey?: string): void {
    persistDraftField({
      field: partsWriteRef.current,
      save: () => submissionKey
        ? saveThreadDraftParts(userId, threadId, parts, observedStopRequestIdsRef.current, submissionKey)
        : saveThreadDraftParts(userId, threadId, parts, observedStopRequestIdsRef.current),
      originThreadId: threadId,
      originEpoch: bindingEpochRef.current,
      isStillBound,
      onStale: handleDraftWriteConflict,
      onFailure: () => setActionError(t('ai.runtime.action.draftSaveFailed')),
    })
  }

  /**
   * 草稿写入口。`edit` 落盘到该 Thread 的持久记录；`history`（上下键浏览）与 `restore`（Stop 回执已原子落盘）只更新内存。
   */
  function setDraft(next: ComposerPart[], source: 'edit' | 'history' | 'restore' = 'edit') {
    draftRevisionRef.current += 1
    if (source === 'edit') {
      persistParts(next)
    }
    draftRef.current = next
    setDraftState(next)
  }

  /** 消息已冻结进未决请求：清空 composer 并落盘，不计作用户编辑。 */
  function clearSubmittedParts(key: string): void {
    submissionRef.current = { key, revision: ++draftRevisionRef.current, local: true }
    persistParts([], key)
    draftRef.current = []
    setDraftState([])
  }

  function ownsSubmission(key: string): boolean {
    return submissionRef.current?.key === key && submissionRef.current.revision === draftRevisionRef.current
  }

  function acceptSubmission(key: string): void {
    if (ownsSubmission(key)) {
      submissionRef.current = null
      draftRevisionRef.current += 1
      draftRef.current = []
      setDraftState([])
    }
  }

  /**
   * Stop 或确定失败后把未消费的本地草稿恢复到对应编辑区。已有内容的编辑器绝不覆盖；非当前绑定的 Thread 只写它自己的持久记录。
   */
  async function restorePendingDraft(
    originUserId: string,
    originThreadId: string,
    originEpoch: number,
    pending: BoundPendingMessage,
    rejected: boolean,
  ): Promise<void> {
    // 持久化的 submissionKey 只能证明草稿归属，不能恢复原面板的上传注册表。
    const local = submissionRef.current?.key === pending.idempotencyKey && submissionRef.current.local
    const parts = local ? pending.localDraft : pending.localDraft.filter((part) => part.type !== 'attachment')
    let storeFailed = false
    try {
      await restoreThreadDraftParts(originUserId, originThreadId, parts, pending.idempotencyKey)
    } catch {
      storeFailed = true
    }
    // await 之后重新校验身份：原 Thread 的失败消息绝不回填进新 Thread 的编辑区。
    // 只要本面板草稿仍归属本次提交且编辑区为空，IndexedDB 失败也不得让用户输入从界面丢失。
    if (!isStillBound(originThreadId, originEpoch)) return
    function appendError(message: string) {
      setActionError((detail) => detail ? `${detail} ${message}` : message)
    }
    if (ownsSubmission(pending.idempotencyKey) && !hasMessageContent(draftRef.current)) {
      draftRef.current = parts
      setDraftState(parts)
    } else if (storeFailed) {
      appendError(t('ai.runtime.action.draftRestoreFailed'))
    }
    if (rejected && parts.length !== pending.localDraft.length) {
      appendError(t('ai.runtime.action.reattachFiles'))
    }
  }

  /** 用权威记录对齐编辑区；attachment 不落盘，因此保留当前页面仍持有的附件。 */
  function applyRecordToEditor(record: ThreadDraftRecord): void {
    if (!record.submissionKey) {
      submissionRef.current = null
    }
    const attachments = draftRef.current.filter((part) => part.type === 'attachment')
    const parts = attachments.length === 0 ? record.parts : [...record.parts, ...attachments]
    if (partsKey(parts) !== partsKey(draftRef.current)) {
      draftRef.current = parts
      setDraftState(parts)
    }
  }

  /**
   * 按 (threadId, stopRequestId) 原子幂等合并一批 Stop 回执。
   *
   * 只有当前绑定 Thread（且 epoch 未变）的编辑区会被更新；后代 Thread 的回执写它们各自的持久记录。合并失败绝不静默：原回执保留下来供手动重试，
   * 并明确区分「Stop 已完成」与「草稿未恢复」。返回是否全部合并成功。
   */
  async function applyStopReceipts(
    receipts: readonly HarnessStoppedThreadReceiptDTO[],
    boundThreadId: string,
    epoch: number,
    targetUserId = userId,
  ): Promise<boolean> {
    let allApplied = true
    for (const receipt of receipts) {
      const key = `${receipt.threadId}:${receipt.stopRequestId}`
      const revisionBefore = draftRevisionRef.current
      try {
        const record = await applyStopReceipt(targetUserId, receipt)
        // await 之后重新校验绑定身份：旧 Thread 的合并结果绝不写进新 Thread 的编辑区。
        if (!isStillBound(boundThreadId, epoch)) {
          continue
        }
        failedReceiptsRef.current.delete(key)
        if (receipt.threadId !== boundThreadId) {
          continue
        }
        if (observedStopRequestIdsRef.current.includes(receipt.stopRequestId)) {
          // 本标签页此前已把这条回执写进编辑区：再次投递既不重复追加，也不回退用户随后的编辑。
          continue
        }
        if (!hasUnsavedDraft() && draftRevisionRef.current === revisionBefore) {
          // 编辑区没有未落盘的输入：无论是本次事务合并还是别的标签页已合并，记录都是权威结果。
          applyRecordToEditor(record)
          observedStopRequestIdsRef.current = record.appliedStopRequestIds
          partsWriteRef.current.dirty = false
          setWriteConflict(false)
          continue
        }
        // 合并期间用户又编辑过：不拿迟到结果覆盖用户输入，而是把回执内容与当前输入合并后沿同一条链落盘。
        const cancelledInputs = receipt.cancelledInputs ?? []
        const parts = prependCancelledMessages(cancelledInputs, draftRef.current)
        // 其他标签已落盘的回执尚未进入本地输入，不能代为确认。
        observedStopRequestIdsRef.current = [...observedStopRequestIdsRef.current, receipt.stopRequestId]
        setDraft(parts)
        // 只在本次合入时判断，等待后代回执期间可能已发生新的写冲突。
        if (record.appliedStopRequestIds.every((id) => observedStopRequestIdsRef.current.includes(id))) {
          setWriteConflict(false)
        }
      } catch {
        if (isStillBound(boundThreadId, epoch)) {
          // 等待事务时另一通道可能已恢复当前分支；同请求号的后代仍需独立恢复。
          if (receipt.threadId === boundThreadId && observedStopRequestIdsRef.current.includes(receipt.stopRequestId)) {
            failedReceiptsRef.current.delete(key)
            continue
          }
          failedReceiptsRef.current.set(key, receipt)
        }
        allApplied = false
      }
    }
    if (isStillBound(boundThreadId, epoch)) {
      setDraftRestoreError(failedReceiptsRef.current.size > 0 ? t('ai.runtime.action.draftRestoreFailed') : null)
    }
    return allApplied
  }

  /**
   * 整份写入被存储层判定为陈旧（记录里已有本 UI 尚未观察到的恢复内容）时的收尾：不清空、不回退用户输入，明确提示，并通过已有的 Stop
   * 回执通道把恢复内容合并进编辑区。没有可用回执时保留提示等待快照带来回执。
   */
  function handleDraftWriteConflict(): void {
    setWriteConflict(true)
    const unobserved = stopReceipts.filter(
      (receipt) => !observedStopRequestIdsRef.current.includes(receipt.stopRequestId),
    )
    if (unobserved.length === 0) {
      return
    }
    void applyStopReceipts(unobserved, threadId, bindingEpochRef.current)
  }

  /** 可见的手动重试：优先重投失败过的回执，否则用当前快照回执；不做自动无限重试。 */
  function retryDraftRestore(): void {
    const receipts = failedReceiptsRef.current.size > 0
      ? [...failedReceiptsRef.current.values()]
      : stopReceipts
    if (receipts.length === 0) {
      // 没有可重投的回执：保留提示，等待快照带来回执后再重试。
      return
    }
    void applyStopReceipts(receipts, threadId, bindingEpochRef.current)
  }

  // 快照通道补偿：刷新、多标签或 Stop 响应丢失后，用该 Thread 自己的持久回执恢复草稿。
  // 与 Stop 响应共用同一次原子幂等合并，因此同一回执不会重复回填。
  const stopReceiptSignature = stopReceipts
    .map((receipt) => `${receipt.threadId}:${receipt.stopRequestId}`)
    .join('|')
  useEffect(() => {
    if (!threadId || stopReceiptSignature.length === 0) {
      return
    }
    if (attemptedReceiptSignatureRef.current === stopReceiptSignature) {
      return
    }
    // 每个回执集合只自动尝试一次：失败不自动重试，保留原回执并提示用户手动重试。
    attemptedReceiptSignatureRef.current = stopReceiptSignature
    void applyStopReceipts(stopReceipts, threadId, bindingEpochRef.current)
    // 只按回执身份补偿；applyStopReceipts 每次渲染都是新引用。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [stopReceiptSignature, threadId])

  return {
    draft,
    draftRef,
    draftRevisionRef,
    draftRestoreError: draftRestoreError ?? (writeConflict ? t('ai.runtime.action.draftWriteConflict') : null),
    setDraft,
    clearSubmittedParts,
    acceptSubmission,
    ownsSubmission,
    restorePendingDraft,
    applyStopReceipts,
    retryDraftRestore,
  }
}
