import { describe, expect, it } from 'vitest'
import { formatBranchModelLabel, formatExecutionModelLabel, formatModelLabel } from '@/features/catalog/model-labels'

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
    expect(formatModelLabel('', 'v1')).toBe('已删除的模型')
    expect(formatModelLabel('', '')).toBe('已删除的模型')
    expect(formatModelLabel(null)).toBe('已删除的模型')
    expect(formatModelLabel('openrouter:model:free', 'high')).toBe('openrouter:model:free (high)')
  })
})

describe('formatExecutionModelLabel', () => {
  it.each([
    ['builtin', { modelId: '11111111-1111-4111-8111-111111111111', variant: 'high' }, 'model', 'model (high)'],
    ['builtin', { modelId: '11111111-1111-4111-8111-111111111111', variant: null }, null, '已删除的模型'],
    ['local', { model: ' openai/gpt-6.2-sol ', effort: ' max ' }, 'model', 'openai/gpt-6.2-sol (max)'],
    ['local', { model: 'model', effort: ' ' }, 'model', 'model'],
    ['local', { model: ' ', effort: 'high' }, 'model', 'Agent 默认值 (high)'],
    ['local', { runtime: 'claude' }, 'model', 'Agent 默认值'],
    ['local', { model: 123, effort: true }, 'model', 'Agent 默认值'],
    ['local', [], null, '已删除的模型'],
    ['local', new Date(0), null, '已删除的模型'],
    ['other', { model: 'model', effort: 'high' }, 'model', 'model'],
    ['other', { model: 'model', effort: 'high' }, null, '已删除的模型'],
  ])('formats %s settings %j as %s', (driver, settings, modelName, label) => {
    expect(formatExecutionModelLabel({ driver, settings, modelName }, 'Agent 默认值')).toBe(label)
  })
})


describe('formatBranchModelLabel', () => {
  it('uses the server driver instead of inferring from an environment name', () => {
    expect(formatBranchModelLabel({
      driver: 'builtin', modelName: 'gpt', variant: 'high',
    }, 'Agent 默认值')).toBe('gpt (high)')
    expect(formatBranchModelLabel({
      driver: 'local', modelName: null, variant: null,
    }, 'Agent 默认值')).toBe('Agent 默认值')
    expect(formatBranchModelLabel({
      driver: 'builtin', modelName: null, variant: null,
    }, 'Agent 默认值')).toBe('已删除的模型')
    expect(formatBranchModelLabel({
      driver: null, modelName: null, variant: null,
    }, 'Agent 默认值')).toBeNull()
  })
})
