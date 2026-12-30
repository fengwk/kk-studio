import type { QueryClient } from '@tanstack/react-query'
import type { ApplicationEventManager } from '@/platform/app-events/manager'
import { isConflictError } from '@/shared/api/client'
import { interactionService } from '@/shared/api/interaction-service'
import { harnessService } from '@/shared/api/harness-service'
import { queryKeys } from '@/shared/lib/query-keys'
import { requestThreadSnapshotRefresh } from '@/features/thread/runtime/state/thread-snapshot-cache'
import { interactionDraftStore } from './interaction-draft-store'
import { reconcileInteractionConflict } from './interaction-conflict'
import type { HarnessToolInputResultDTO } from '@/shared/api/generated/contracts'
import type { Submission } from './questionnaire-types'

interface QuestionnaireContext {
  interactionId: string
  threadId: string
  localQuestion?: { runId: string; questionId: string; answerRequestId: string | null }
  queryClient: QueryClient
  applicationEvents: ApplicationEventManager
  conflictErrorText: string
  conflictStillPendingText: string
  fallbackErrorText: string
  onSuccess?: (result?: HarnessToolInputResultDTO) => void
}

async function refresh({ queryClient, applicationEvents, threadId }: QuestionnaireContext) {
  try {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: queryKeys.interactions.all }),
      requestThreadSnapshotRefresh(queryClient, applicationEvents, threadId),
    ])
    return true
  } catch {
    // 读取失败不代表投递失败，不能因此开放重试。
    return false
  }
}

export async function reloadQuestionnaire(context: QuestionnaireContext, submission?: Submission) {
  const { interactionId, localQuestion, conflictErrorText, conflictStillPendingText, onSuccess } = context
  if (localQuestion && submission?.status !== 'conflict') {
    // 未知投递结果不能只靠回读成功解除；仍须等原请求的拒绝投影或精确重放。
    await refresh(context)
    return
  }
  if (!submission) return
  const outcome = await reconcileInteractionConflict({
    ...context, toolInvocationId: interactionId,
  }).catch(() => 'unverified')
  if (outcome === 'resolved') {
    if (interactionDraftStore.finishSubmission(interactionId, submission, 'resolved')) onSuccess?.()
  } else if (outcome === 'pending') {
    interactionDraftStore.finishSubmission(interactionId, submission, 'discard', localQuestion ? undefined : conflictStillPendingText)
  } else if (!localQuestion) {
    interactionDraftStore.finishSubmission(interactionId, submission, 'readonly', conflictErrorText)
  }
}

export async function submitQuestionnaireAnswer(
  context: QuestionnaireContext,
  request: Pick<Submission, 'id' | 'answers'>,
) {
  const { interactionId, threadId, localQuestion, fallbackErrorText, onSuccess } = context
  // 同一批事件中多个面板可能仍持有未锁定的渲染快照。
  const current = interactionDraftStore.getDraft(interactionId)?.submission
  if (current && current.status !== 'retryable') return
  const submission = interactionDraftStore.startSubmission(interactionId, request, localQuestion?.answerRequestId)
  const { id: submissionId, answers } = submission
  let result: HarnessToolInputResultDTO | undefined
  try {
    if (localQuestion) {
      if (Array.isArray(answers)) throw new Error('The Local answer is unavailable')
      const receipt = await interactionService.submitLocalQuestion(threadId, localQuestion.runId, {
        questionId: localQuestion.questionId,
        requestId: submissionId,
        answer: answers === null ? { kind: 'declined' } : { kind: 'answered', answers },
      })
      if (interactionDraftStore.getDraft(interactionId)?.submission !== submission) return
      const matches = receipt.requestId === submissionId && receipt.questionId === localQuestion.questionId
      if (matches && receipt.status === 'REJECTED') {
        interactionDraftStore.finishSubmission(interactionId, submission, 'discard')
        await refresh(context)
        return
      }
      const refreshed = await refresh(context)
      if (matches && receipt.status === 'ACCEPTED' && refreshed) {
        interactionDraftStore.finishSubmission(interactionId, submission, 'resolved')
      } else {
        interactionDraftStore.finishSubmission(interactionId, submission, 'readonly',
          refreshed ? undefined : context.conflictErrorText)
      }
      return
    } else {
      const { activeControlId: controlId } = await harnessService.getThreadSnapshot(threadId)
      if (interactionDraftStore.getDraft(interactionId)?.submission !== submission) return
      if (!controlId) throw new Error('The active turn is unavailable')
      if (answers !== null && !Array.isArray(answers)) throw new Error('The questionnaire answer is unavailable')
      result = await interactionService.submitToolInput(
        threadId,
        interactionId,
        answers === null
          ? { type: 'DECLINE', submissionId, controlId }
          : { type: 'ANSWER', submissionId, controlId, questionId: interactionId, answers },
      )
    }
  } catch (err) {
    if (isConflictError(err)) {
      if (localQuestion) {
        if (!interactionDraftStore.finishSubmission(interactionId, submission, 'conflict', context.conflictErrorText)) return
        return reloadQuestionnaire(context, interactionDraftStore.getDraft(interactionId)?.submission)
      }
      return reloadQuestionnaire(context, submission)
    }
    const message = err instanceof Error ? err.message : fallbackErrorText
    interactionDraftStore.finishSubmission(interactionId, submission, 'retryable', message)
    return
  }

  if (!interactionDraftStore.finishSubmission(interactionId, submission, 'resolved')) return
  await refresh(context)
  onSuccess?.(result)
}

/** 单选点击：只保留本次标签，再次点击已选项不会取消；单选清空自定义输入。 */
export function toggleSingleOrMultiOption(
  previous: { selectedLabels: string[]; customText: string },
  label: string,
  multiple: boolean,
): { selectedLabels: string[]; customText: string } {
  if (!multiple) {
    return { selectedLabels: [label], customText: '' }
  }
  const exists = previous.selectedLabels.includes(label)
  const nextLabels = exists
    ? previous.selectedLabels.filter((item) => item !== label)
    : [...previous.selectedLabels, label]
  return { ...previous, selectedLabels: nextLabels }
}

/** 自定义输入：单选输入时清空预置选项选择；多选只更新文本。 */
export function applyCustomText(
  previous: { selectedLabels: string[]; customText: string },
  text: string,
  multiple: boolean,
): { selectedLabels: string[]; customText: string } {
  if (!multiple) {
    return { selectedLabels: [], customText: text }
  }
  return { ...previous, customText: text }
}
