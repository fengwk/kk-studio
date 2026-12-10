import { describe, expect, it } from 'vitest'
import { formatExecutionModelLabel, formatModelLabel } from '@/features/catalog/model-labels'

describe('formatModelLabel', () => {
  it('formats logical model names with an optional variant without inventing defaults', () => {
    expect(formatModelLabel('MiniMax-M2.7', 'high')).toBe('MiniMax-M2.7 (high)')
    expect(formatModelLabel('grok-4.7', 'xhigh')).toBe('grok-4.7 (xhigh)')
    expect(formatModelLabel('MiniMax-M2.7')).toBe('MiniMax-M2.7')
    expect(formatModelLabel('group/deep-model', 'deep')).toBe('group/deep-model (deep)')
    expect(formatModelLabel('MiniMax-M2.7', null)).toBe('MiniMax-M2.7')
    expect(formatModelLabel('MiniMax-M2.7', undefined)).toBe('MiniMax-M2.7')
    expect(formatModelLabel('MiniMax-M2.7', '')).toBe('MiniMax-M2.7')
    expect(formatModelLabel('MiniMax-M2.7', '   ')).toBe('MiniMax-M2.7')
    expect(formatModelLabel('', 'v1')).toBe('v1')
    expect(formatModelLabel('', '')).toBe('unknown-model')
  })
})

describe('formatExecutionModelLabel', () => {
  it.each([
    ['builtin', { modelName: 'model', variant: 'high' }, 'model (high)'],
    ['local', { model: ' openai/gpt-6.2-sol ', effort: ' max ' }, 'openai/gpt-6.2-sol (max)'],
    ['local', { model: 'model', effort: ' ' }, 'model'],
    ['local', { model: ' ', effort: 'high' }, 'Agent default (high)'],
    ['local', { runtime: 'claude' }, 'Agent default'],
    ['local', { model: 123, effort: true }, 'Agent default'],
    ['local', [], 'unknown-model'],
    ['local', new Date(0), 'unknown-model'],
    ['other', { model: 'model', effort: 'high' }, 'unknown-model'],
  ])('formats %s settings %j as %s', (driver, settings, label) => {
    expect(formatExecutionModelLabel({ driver, settings }, 'Agent default')).toBe(label)
  })
})
