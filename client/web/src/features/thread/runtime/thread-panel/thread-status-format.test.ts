import { aggregateEntryUsage } from '@/features/thread/runtime/thread-timeline/turn-usage'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'
import { describe, expect, it } from 'vitest'
import { buildThreadStatusModel, formatThreadStatusLabel, formatUsageDetails } from '@/features/thread/runtime/thread-panel/thread-status-format'
import { isExitPendingStatus, isThreadActiveStatus } from '@/shared/lib/thread-execution-status'
import type { UsageCost } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { setLocale, translate as t } from '@/shared/i18n'

const EMPTY_USAGE = {
  input: 0,
  output: 0,
  cacheRead: 0,
  cacheWrite: 0,
  reasoning: null as number | null,
  providerTotal: null as number | null,
  cost: null as UsageCost | null,
}

describe('thread status formatting', () => {
  it.each([
    'RUNNING', 'EXIT_PENDING', 'WAITING', 'IDLE',
  ])('localizes %s through its runtime status key', (status) => {
    expect(formatThreadStatusLabel(status, (key) => `translated:${key}`))
      .toBe(`translated:ai.runtime.thread.status.${status}`)
  })

  it.each([null, undefined, ''])('omits an absent status: %s', (status) => {
    expect(formatThreadStatusLabel(status)).toBe('')
  })

  it('preserves an unknown status without inventing a localized state', () => {
    expect(formatThreadStatusLabel('UNRECOGNIZED')).toBe('UNRECOGNIZED')
    expect(formatThreadStatusLabel('WAITING_APPROVAL')).toBe('WAITING_APPROVAL')
  })

  it('formats genuine four-state labels with default translator', () => {
    expect(formatThreadStatusLabel('RUNNING')).toBe('运行中')
    expect(formatThreadStatusLabel('EXIT_PENDING')).toBe('等待退出确认')
    expect(formatThreadStatusLabel('WAITING')).toBe('等待异步结果')
    expect(formatThreadStatusLabel('IDLE')).toBe('空闲')
  })

  it('classifies exit pending and every non-idle status without treating it as idle', () => {
    // 测试意图：EXIT_PENDING 是显式退出待确认事实，所有非 IDLE 状态都仍有待收敛工作。
    expect(isExitPendingStatus('EXIT_PENDING')).toBe(true)
    expect(isExitPendingStatus('RUNNING')).toBe(false)
    expect(isThreadActiveStatus('EXIT_PENDING')).toBe(true)
    expect(isThreadActiveStatus('RUNNING')).toBe(true)
    expect(isThreadActiveStatus('WAITING')).toBe(true)
    expect(isThreadActiveStatus('IDLE')).toBe(false)
    expect(isThreadActiveStatus(undefined)).toBe(false)
  })

  it('omits missing usage instead of manufacturing zero', () => {
    expect(buildThreadStatusModel({}).segments.map(segment => segment.key)).toEqual(['environment'])
  })
  it('shows context and known usage in both languages', () => {
    for (const locale of ['zh-CN', 'en-US'] as const) {
      setLocale(locale)
      const usage = { ...EMPTY_USAGE, contextInputTokens: 50 }
      const segments = buildThreadStatusModel({ branchUsage: usage, contextWindow: 100 }, t).segments
      expect(segments[1].text).toContain('50%')
      expect(segments[1].text).not.toContain('—')
    }
    setLocale('zh-CN')
  })
  it('keeps environment identity and unavailable status', () => {
    expect(buildThreadStatusModel({ environment: { environmentId: 'id', environmentName: 'Host' }, environmentReady: false }).segments[0].text).toContain('Host')
    expect(buildThreadStatusModel({ environment: { environmentId: 'id' }, environmentReady: false }).segments[0].text).toBeTruthy()
    expect(buildThreadStatusModel({ environment: { environmentId: 'id', environmentName: 'Host' } }).segments[0].text).toContain('Host')
  })
})

describe('usage details', () => {
  it('omits every unknown field and retains complete numbers and genuine zero', () => {
    const facts = { ...EMPTY_USAGE, input: 123456, output: null, cacheRead: null, cacheWrite: null, cost: null }
    expect(formatUsageDetails(facts, t)).toBe('输入 token: 123456')
    expect(formatUsageDetails({ ...facts, input: null }, t)).toBe('')
    expect(formatUsageDetails(EMPTY_USAGE, t)).toContain('输入 token: 0')
  })
  it('lists exact prices, their sources, missing steps and subtask exclusion', () => {
    const title = formatUsageDetails({ ...EMPTY_USAGE, costs: [{ currency: 'USD', amount: '0.000000001', estimated: true }, { currency: 'EUR', amount: '2' }], missingSteps: 2, excludesJobs: true, decodeTokens: 0, decodeDurationMillis: 1000 }, t)
    for (const text of ['0.000000001', '本机程序估算', '目录价计算', '2 个步骤没有用量', '不含子任务', '0 tok/s']) expect(title).toContain(text)
  })
})

describe('status context limit', () => {
  const text = (driver: string, contextWindow: number | null) => buildThreadStatusModel({
    driver,
    contextWindow,
    branchUsage: aggregateEntryUsage([{
      sessionId: 's', entryId: 'a', parentEntryId: null, entryType: 'MESSAGE', createdAt: 1, usageCost: null,
      payload: {
        message: { role: 'ASSISTANT', contents: [] },
        assistantMetadata: { nativeStep: { contextTokens: 6000, contextWindow: 50000 } },
      },
    } as unknown as HarnessSessionEntryDTO]),
  }).segments.find(segment => segment.key === 'usage')?.text

  // Local Thread 没有服务端上限，占用比例取原生步骤上报的窗口；Builtin 模型已删除时不沿用历史窗口。
  it('uses the Local step window for Local threads only', () => {
    expect(text('local', null)).toContain('12%')
    expect(text('builtin', null)).not.toContain('%')
    expect(text('local', 10000)).toContain('60%')
  })
})
