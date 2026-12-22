import { asRecord, getRecordList } from '@/features/thread/runtime/thread-timeline/payload-json'
import { getString } from '@/shared/lib/value'
import {
  accumulateTurnUsage,
  parseAssistantUsage,
} from '@/features/thread/runtime/thread-timeline/turn-usage-format'
import type { TurnUsage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'

/**
 * 当前 branch（root-to-head 全 Entry）的累计 usage，纯函数、只看 Entry 事实。
 *
 * 直接遍历**全部** Entry 的真实模型输出事实——MESSAGE / CUSTOM_MESSAGE 的 ASSISTANT
 * `assistantMetadata`，以及 COMPACTION 结果的 canonical `assistantMetadata`——并读取
 * 投影 `usageCost`，不依赖任何对话消息、卡片 visible、TURN_END 是否已投影，也不加入虚拟消息或
 * flags：因此 compaction 回合等被隐藏内容里真实发生的 token/费用同样进入累计，不会从事实漏计。
 * 无模型 metadata 的人工 ASSISTANT 不计；只累加已知部分，按已关闭步骤记录缺失用量数量，不创造零。
 */
export function aggregateEntryUsage(
  entries: readonly HarnessSessionEntryDTO[],
): TurnUsage | null {
  let total: TurnUsage | null = null
  let closedSteps = 0, missingSteps = 0
  let stepKnown = false
  let contextWindow: number | null = null
  let excludesJobs = false
  for (const entry of entries) {
    const payload = asRecord(entry.payload)
    if (entry.entryType === 'TURN_START') { stepKnown = false; contextWindow = typeof payload.contextWindow === 'number' && payload.contextWindow > 0 ? payload.contextWindow : null }
    if (entry.entryType === 'TURN_END') { closedSteps++; if (!stepKnown) missingSteps++ }
    if (entry.entryType === 'NOTIFICATION' && payload.kind === 'JOB_RESULT') excludesJobs = true
    for (const content of getRecordList(asRecord(payload.message).contents)) {
      if (typeof content.detailsJson !== 'string') continue
      try { if (asRecord(JSON.parse(content.detailsJson)).kind === 'job.started') excludesJobs = true } catch { /* Non-JSON tool details are not job facts. */ }
    }
    let metadata: unknown
    if (entry.entryType === 'COMPACTION') {
      // 压缩结果也是真实模型输出：canonical assistantMetadata 与 Entry.usageCost 是同一份事实。
      metadata = payload.assistantMetadata
    } else if (entry.entryType === 'MESSAGE' || entry.entryType === 'CUSTOM_MESSAGE') {
      const message = asRecord(payload.message)
      if (getString(message.role) !== 'ASSISTANT') {
        continue
      }
      metadata = payload.assistantMetadata
    } else {
      continue
    }
    const usage = parseAssistantUsage(metadata, entry.usageCost ?? null)
    if (usage && usage.contextWindow == null) usage.contextWindow = contextWindow
    if (usage?.input != null && usage.output != null) stepKnown = true
    total = accumulateTurnUsage(total, usage)
  }
  if (closedSteps && !total) total = parseAssistantUsage({})
  if (total) {
    if (closedSteps) total.missingSteps = missingSteps
    total.excludesJobs = excludesJobs
  }
  return total
}
