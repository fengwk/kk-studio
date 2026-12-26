import { createUuid } from '@/shared/lib/uuid'
import { describe, expect, it } from 'vitest'
import { interactionDraftStore } from './interaction-draft-store'

describe('interaction-draft-store', () => {
  it('preserves draft across updates and returns isolated draft objects', () => {
    const intId = createUuid()
    interactionDraftStore.updateQuestionDraft(intId, 0, () => ({
      selectedLabels: ['1080P'],
      customText: '',
    }))

    const draft = interactionDraftStore.getDraft(intId)
    expect(draft?.questionDrafts[0]?.selectedLabels).toEqual(['1080P'])

    // 更新第二题
    interactionDraftStore.updateQuestionDraft(intId, 1, () => ({
      selectedLabels: ['成片'],
      customText: '源文件',
    }))

    const updated = interactionDraftStore.getDraft(intId)
    expect(updated?.questionDrafts[0]?.selectedLabels).toEqual(['1080P'])
    expect(updated?.questionDrafts[1]?.selectedLabels).toEqual(['成片'])
    expect(updated?.questionDrafts[1]?.customText).toBe('源文件')
  })

  it('freezes submission and records non-recoverable error', () => {
    const intId = createUuid()
    const id = createUuid()
    const submission = interactionDraftStore.startSubmission(intId, { id, answers: [['1080P']] })
    expect(interactionDraftStore.getDraft(intId)?.submission).toEqual({
      id, answers: [['1080P']], status: 'submitting',
    })

    interactionDraftStore.finishSubmission(intId, submission, 'readonly', 'Conflict 409')
    const draft = interactionDraftStore.getDraft(intId)
    expect(draft?.submission).toEqual({ id, answers: [['1080P']], status: 'readonly' })
    expect(draft?.error).toBe('Conflict 409')
  })
})
