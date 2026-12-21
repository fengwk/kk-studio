import { describe, expect, it } from 'vitest'
import { mergeSkillCheckResult } from './environment-resource-utils'

describe('skill check reconciliation', () => {
  it.each(['modified', 'missing', 'invalid'])('preserves authoritative %s state against stale checks', (status) => {
    const item = { name: 'review', status, contentHash: 'same' }
    expect(mergeSkillCheckResult(item, {
      name: 'review', status: 'update', contentHash: 'same', targetCommit: 'old',
    })).toBe(item)
  })
  it('preserves changed content against stale checks', () => {
    const item = { name: 'review', status: 'installed', contentHash: 'new' }
    expect(mergeSkillCheckResult(item, {
      name: 'review', status: 'update', contentHash: 'old',
    })).toBe(item)
  })
})
