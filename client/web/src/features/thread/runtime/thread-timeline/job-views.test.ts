import { describe, expect, it } from 'vitest'
import type { HarnessJobDTO } from '@/shared/api/generated/contracts'
import type { DialogueMessage, ToolDialogueMessage } from './thread-timeline-types'
import { createJobViewResolver, resolveJobViews } from './job-views'

const call: ToolDialogueMessage = { id: 'call', callIdentity: 'assistant:0', subjectEntryId: 'assistant', createdAt: 100, role: 'tool', phase: 'call', toolCallId: 'tool', toolName: 'task', rendererKey: 'task', arguments: '{"prompt":"Inspect"}', contents: [] }
const result: ToolDialogueMessage = { ...call, id: 'result', phase: 'result', details: { kind: 'job.started', jobId: 'job', jobKind: 'SUBAGENT', title: 'Inspect' } }
const job: HarnessJobDTO = { waitingJobs: null, jobId: 'job', kind: 'SUBAGENT', status: 'RUNNING', title: 'Inspect', toolCallId: 'tool', agent: 'Coder', model: 'model', activity: 'Reading', turns: 2, toolCalls: 3, childThreadId: null, startedAt: 50, deadlineAt: null, stoppable: true }
const receipt = (status = 'COMPLETED', id = 'receipt'): DialogueMessage => ({ id, subjectEntryId: id, createdAt: 300, role: 'entry', kind: 'notification', title: 'Done', text: 'raw', notification: { kind: 'JOB_RESULT', sourceThreadId: null, waitReminder: null, job: { jobId: 'job', kind: 'SUBAGENT', status: status as 'COMPLETED', title: 'Inspect', toolCallId: 'tool', agent: 'Reviewer', childThreadId: null, report: 'Report', error: null } } })

describe('job views', () => {
  it('resolves unknown dispatch, live snapshot, stopping, and terminal precedence', () => {
    expect(resolveJobViews([call, result], []).byToolCall.get('assistant:0')).toMatchObject({ status: 'UNKNOWN', startedAt: 100 })
    for (const status of ['RUNNING', 'STOPPING'] as const) expect(resolveJobViews([call, result], [{ ...job, status }]).byToolCall.get('assistant:0')).toMatchObject({ status, agent: 'Coder', model: 'model', startedAt: 50, stoppable: true })
    const resolved = resolveJobViews([call, result, receipt(), receipt('FAILED', 'last')], [job])
    expect(resolved.byToolCall.get('assistant:0')).toMatchObject({ status: 'FAILED', agent: 'Reviewer', endedAt: 300, startedAt: 50, stoppable: false })
    expect([...resolved.anchoredReceipts]).toEqual(['receipt', 'last'])
  })
  it('matches repeated tool ids to the latest preceding dispatch, not other entries', () => {
    const next = { ...call, id: 'next', callIdentity: 'assistant-2:0' }
    const nextResult = { ...result, id: 'next-result', callIdentity: next.callIdentity, details: { ...result.details, jobId: 'next-job' } }
    const resolved = resolveJobViews([receipt('COMPLETED', 'early'), call, result, receipt(), next, nextResult, receipt('FAILED', 'later')], [])
    expect(resolved.anchoredReceipts.has('early')).toBe(false)
    expect(resolved.byToolCall.get('assistant:0')?.status).toBe('COMPLETED')
    expect(resolved.receiptTargets.get('later')).toBe('assistant-2:0')
  })
  it('uses dispatch order when older results arrive after a newer call', () => {
    const next = { ...call, id: 'new', callIdentity: 'new:0', rendererKey: 'native' }
    const views = resolveJobViews([{ ...call, rendererKey: 'native' }, next, result, receipt()], [])
    expect(views.receiptTargets.get('receipt')).toBe('new:0')
  })
  it('supports native jobs, unrelated snapshots, null associations, and unloaded dispatch', () => {
    const native = { ...call, rendererKey: 'native' }
    expect(resolveJobViews([native], [job]).byToolCall.size).toBe(1)
    expect(resolveJobViews([native, receipt()], []).byToolCall.get('assistant:0')?.status).toBe('COMPLETED')
    expect(resolveJobViews([receipt()], [job]).anchoredReceipts.size).toBe(0)
    expect(resolveJobViews([call], [{ ...job, toolCallId: null }]).byToolCall.size).toBe(0)
    expect(resolveJobViews([call, { ...result, callIdentity: 'unloaded' }], [job]).byToolCall.size).toBe(0)
  })
  it('reuses views across text deltas and equivalent tool projections', () => {
    const resolve = createJobViewResolver()
    const jobs = [job]
    const initial = resolve([call, result], jobs)
    const text: DialogueMessage = { id: 'text', subjectEntryId: null, createdAt: 1, role: 'assistant', text: 'delta', status: 'streaming' }
    expect(resolve([{ ...call }, { ...result }, text], jobs)).toBe(initial)
    expect(resolve([call, result], [])).not.toBe(initial)
  })
  it('measures 2000 dispatches reproducibly', () => {
    const messages = Array.from({ length: 2000 }, (_, index) => [
      { ...call, id: `call-${index}`, callIdentity: `${index}:0`, toolCallId: `${index}` },
      { ...result, id: `result-${index}`, callIdentity: `${index}:0`, toolCallId: `${index}` },
    ]).flat()
    const start = performance.now()
    const resolved = resolveJobViews(messages, [])
    const elapsed = performance.now() - start
    expect(resolved.byToolCall.size).toBe(2000)
    console.info(`resolveJobViews: 2000 dispatches / 4000 messages: ${elapsed.toFixed(2)} ms`)
  })
})
