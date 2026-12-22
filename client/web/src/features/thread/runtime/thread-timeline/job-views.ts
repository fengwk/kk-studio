import type { HarnessJobDTO } from '@/shared/api/generated/contracts'
import type { DialogueMessage, ToolDialogueMessage } from './thread-timeline-types'
import { parseJobStarted, type JobReceipt } from './job-facts'

export interface JobCardView {
  jobId: string
  kind: HarnessJobDTO['kind']
  status: HarnessJobDTO['status']
  title: string
  agent: string | null
  model: string | null
  activity: string | null
  waitingJobs: number | null
  turns: number | null
  toolCalls: number | null
  childThreadId: string | null
  startedAt: number | null
  deadlineAt: number | null
  endedAt: number | null
  report: string | null
  error: string | null
  stoppable: boolean
}
export interface JobViews {
  byToolCall: Map<string, JobCardView>
  anchoredReceipts: Set<string>
  receiptTargets: Map<string, string>
}
export const jobCallKey = (call: ToolDialogueMessage): string => call.callIdentity ?? call.cardKey ?? call.id

export function resolveJobViews(messages: readonly DialogueMessage[], jobs: readonly HarnessJobDTO[]): JobViews {
  const byToolCall = new Map<string, JobCardView>()
  const anchoredReceipts = new Set<string>()
  const receiptTargets = new Map<string, string>()
  const snapshotByCall = new Map(jobs.filter((job) => job.toolCallId).map((job) => [job.toolCallId!, job]))
  const calls = new Map<string, ToolDialogueMessage>()
  const latest = new Map<string, string>()
  const position = new Map<string, number>()
  function associate(call: ToolDialogueMessage, key: string) {
    const previous = latest.get(call.toolCallId)
    if (!previous || position.get(key)! > position.get(previous)!) latest.set(call.toolCallId, key)
  }
  const terminal = new Set<string>()
  const blank = (call: ToolDialogueMessage, job: { jobId: string; kind: JobCardView['kind']; title: string; agent?: string | null; childThreadId?: string | null }): JobCardView => ({
    jobId: job.jobId, kind: job.kind, status: 'UNKNOWN', title: job.title, agent: job.agent ?? null,
    childThreadId: job.childThreadId ?? null, startedAt: call.createdAt, deadlineAt: null, endedAt: null,
    model: null, activity: null, waitingJobs: null, turns: null, toolCalls: null, report: null, error: null, stoppable: false,
  })
  for (const message of messages) {
    if (message.role === 'tool' && message.phase === 'call') {
      const key = jobCallKey(message)
      position.set(key, calls.size)
      calls.set(key, message)
      if (message.rendererKey === 'native') associate(message, key)
    } else if (message.role === 'tool' && message.phase === 'result') {
      const started = parseJobStarted(message.details)
      const key = jobCallKey(message)
      const call = calls.get(key)
      if (started && call) {
        associate(call, key)
        byToolCall.set(key, blank(call, { ...started, kind: started.jobKind, childThreadId: started.threadId }))
      }
    } else if (message.role === 'entry' && message.kind === 'notification') {
      const receipt: JobReceipt | null = message.notification.job
      const key = receipt?.toolCallId ? latest.get(receipt.toolCallId) : undefined
      const call = key ? calls.get(key) : undefined
      if (receipt && key && call) {
        const snapshot = snapshotByCall.get(call.toolCallId)
        const prior = snapshot?.jobId === receipt.jobId ? { ...blank(call, receipt), ...snapshot } : byToolCall.get(key) ?? blank(call, receipt)
        byToolCall.set(key, { ...prior, ...receipt, endedAt: message.createdAt, stoppable: false })
        terminal.add(key)
        anchoredReceipts.add(message.id)
        receiptTargets.set(message.id, key)
      }
    }
  }
  for (const job of jobs) {
    const key = job.toolCallId ? latest.get(job.toolCallId) : undefined
    const call = key ? calls.get(key) : undefined
    if (!key || !call || terminal.has(key)) continue
    byToolCall.set(key, { ...blank(call, job), ...job, report: null, error: null, endedAt: null })
  }
  return { byToolCall, anchoredReceipts, receiptTargets }
}

/** Text deltas do not invalidate job facts. Each panel owns its cache. */
export function createJobViewResolver() {
  let previous: string[] = []
  let previousJobs: readonly HarnessJobDTO[] | undefined
  let result: JobViews = { byToolCall: new Map(), anchoredReceipts: new Set(), receiptTargets: new Map() }
  return (messages: readonly DialogueMessage[], jobs: readonly HarnessJobDTO[]) => {
    const relevant = messages.filter((message) => message.role === 'tool' || (message.role === 'entry' && message.kind === 'notification'))
    const facts = relevant.map((message) => message.role === 'tool'
      ? JSON.stringify([message.id, message.phase, message.callIdentity, message.cardKey, message.toolCallId, message.toolName, message.rendererKey, message.createdAt, message.phase === 'call' ? message.arguments : parseJobStarted(message.details)])
      : message.role === 'entry' && message.kind === 'notification' ? JSON.stringify([message.id, message.createdAt, message.notification.job]) : '')
    if (jobs === previousJobs && facts.length === previous.length && facts.every((fact, index) => fact === previous[index])) return result
    previous = facts
    previousJobs = jobs
    result = resolveJobViews(relevant, jobs)
    return result
  }
}
