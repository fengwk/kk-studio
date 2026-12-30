import { useSyncExternalStore } from 'react'
import type { InteractionDraft, QuestionDraft, Submission } from './questionnaire-types'

const drafts = new Map<string, InteractionDraft>()
const listeners = new Set<() => void>()
const emptyDraft: InteractionDraft = { questionDrafts: {} }

function publish(interactionId: string, draft: InteractionDraft | undefined) {
  if (draft) drafts.set(interactionId, draft)
  else drafts.delete(interactionId)
  for (const listener of listeners) listener()
}

export const interactionDraftStore = {
  getDraft(interactionId: string) {
    return drafts.get(interactionId)
  },

  updateQuestionDraft(
    interactionId: string,
    questionIndex: number,
    updater: (prev: QuestionDraft) => QuestionDraft,
  ) {
    const { questionDrafts } = drafts.get(interactionId) ?? emptyDraft
    const previous = questionDrafts[questionIndex] ?? { selectedLabels: [], customText: '' }
    const next = updater(previous)
    if (next === previous) return
    publish(interactionId, { questionDrafts: { ...questionDrafts, [questionIndex]: next } })
  },

  startSubmission(
    interactionId: string,
    { id, answers }: Pick<Submission, 'id' | 'answers'>,
    localAnswerRequestId?: string | null,
  ) {
    const { questionDrafts } = drafts.get(interactionId) ?? emptyDraft
    const submission: Submission = { id, answers, status: 'submitting', localAnswerRequestId }
    publish(interactionId, { questionDrafts, submission })
    return submission
  },

  finishSubmission(
    interactionId: string,
    submission: Submission,
    outcome: Exclude<Submission['status'], 'submitting'> | 'discard' | 'resolved',
    error?: string,
  ) {
    const draft = drafts.get(interactionId)
    // 精确重试复用 id，但每次请求和回读只可更新自己看到的提交。
    if (draft?.submission !== submission) return false
    if (outcome === 'resolved') {
      publish(interactionId, undefined)
    } else if (outcome === 'discard') {
      publish(interactionId, { questionDrafts: draft.questionDrafts, error })
    } else {
      publish(interactionId, { ...draft, submission: { ...submission, status: outcome }, error })
    }
    return true
  },

  clear() {
    if (drafts.size === 0) return
    drafts.clear()
    for (const listener of listeners) listener()
  },

  subscribe(listener: () => void) {
    listeners.add(listener)
    return () => {
      listeners.delete(listener)
    }
  },
}

export function useInteractionDraft(interactionId: string): InteractionDraft {
  return useSyncExternalStore(interactionDraftStore.subscribe, () => drafts.get(interactionId)) ?? emptyDraft
}
