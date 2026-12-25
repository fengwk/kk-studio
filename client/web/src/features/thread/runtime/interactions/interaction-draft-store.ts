import { useSyncExternalStore } from 'react'
import type { InteractionDraft, QuestionDraft, QuestionnaireAnswers } from './questionnaire-types'

const drafts = new Map<string, InteractionDraft>()
const listeners = new Set<() => void>()

function notifyListeners() {
  for (const listener of listeners) {
    listener()
  }
}

function getDraft(interactionId: string): InteractionDraft {
  let draft = drafts.get(interactionId)
  if (!draft) {
    draft = { interactionId, questionDrafts: {} }
    drafts.set(interactionId, draft)
  }
  return draft
}

function patchDraft(interactionId: string, patch: Partial<InteractionDraft>) {
  drafts.set(interactionId, { ...getDraft(interactionId), ...patch })
  notifyListeners()
}

export const interactionDraftStore = {
  getDraft,

  updateQuestionDraft(
    interactionId: string,
    questionIndex: number,
    updater: (prev: QuestionDraft) => QuestionDraft,
  ) {
    const { questionDrafts } = getDraft(interactionId)
    const previous = questionDrafts[questionIndex] ?? { selectedLabels: [], customText: '' }
    patchDraft(interactionId, {
      questionDrafts: { ...questionDrafts, [questionIndex]: updater(previous) },
      // 修改选项后，上一次提交的错误提示不再适用。
      error: null,
    })
  },

  /** 冻结提交身份与内容：失败后按同一身份精确重试。 */
  freezeSubmission(
    interactionId: string,
    submissionId: string,
    answers?: QuestionnaireAnswers,
    declined?: boolean,
  ) {
    patchDraft(interactionId, {
      frozenSubmissionId: submissionId,
      frozenAnswers: answers,
      frozenDeclined: declined,
      isSubmitting: true,
      error: null,
    })
  },

  markSubmitting(interactionId: string) {
    patchDraft(interactionId, { isSubmitting: true })
  },

  /** 提交失败：保留冻结的身份；`isNonRecoverable` 时只能查看，不能再次提交。 */
  setSubmissionError(interactionId: string, error: string, isNonRecoverable: boolean) {
    patchDraft(interactionId, { isSubmitting: false, error, isNonRecoverable })
  },

  /** 提交被明确拒绝而事项仍待处理：作废这次提交身份并解除只读，已填内容保留供重新确认。 */
  discardSubmission(interactionId: string, error: string | null) {
    patchDraft(interactionId, {
      isSubmitting: false,
      error,
      isNonRecoverable: false,
      frozenSubmissionId: undefined,
      frozenAnswers: undefined,
      frozenDeclined: undefined,
    })
  },

  clearDraft(interactionId: string) {
    drafts.delete(interactionId)
    notifyListeners()
  },

  subscribe(listener: () => void) {
    listeners.add(listener)
    return () => {
      listeners.delete(listener)
    }
  },
}

export function useInteractionDraft(interactionId: string): InteractionDraft {
  return useSyncExternalStore(interactionDraftStore.subscribe, () => getDraft(interactionId))
}
