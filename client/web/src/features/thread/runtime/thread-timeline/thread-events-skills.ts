import { asRecord, getRecordList, integerValue } from '@/features/thread/runtime/thread-timeline/payload-json'
import type { ThreadEventRecord, TurnSkillsSection } from '@/features/thread/runtime/thread-timeline/thread-events-types'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'
import { SKILLS_SECTION } from '@/shared/lib/system-section-labels'

/** undefined：已加载的历史里还没有出现能确定技能段落的 SYSTEM。 */
type SkillsState = TurnSkillsSection | null | undefined

/** SYSTEM 只在内容变化时写入，因此未提及技能段落的条目沿用之前的状态。 */
function applySystemEntry(entry: HarnessSessionEntryDTO, current: SkillsState): SkillsState {
  const payload = asRecord(entry.payload)
  const section = getRecordList(payload.sections).find(item => item.name === SKILLS_SECTION)
  if (section) {
    return { sessionId: entry.sessionId, entryId: entry.entryId, bytes: Number(section.bytes) }
  }
  const removed = Array.isArray(payload.removedSections) && payload.removedSections.includes(SKILLS_SECTION)
  return payload.baseline === true || removed ? null : current
}

/** 只有真正到达模型的 Turn 才有“加载的技能”；准备失败的 Turn 不能沿用上一轮。 */
function reachedModel(entry: HarnessSessionEntryDTO): boolean {
  if (entry.entryType === 'ASSISTANT_ERROR') {
    const attempt = asRecord(asRecord(entry.payload).attempt)
    return (integerValue(attempt.sequence) ?? 0) > 0
  }
  return entry.entryType === 'MODEL_ATTEMPT_FAILURE'
    || entry.entryType === 'ASSISTANT_ABORTED'
    || (entry.entryType === 'MESSAGE' && asRecord(asRecord(entry.payload).message).role === 'ASSISTANT')
}

/**
 * 以 SYSTEM 条目为唯一依据，为每轮事件标注当轮生效的技能段落。
 * SYSTEM 属于紧随其后的 TURN_START（由 TurnCommitter 插入在 TURN_START 之前）：它在上一轮
 * TURN_END 之后更新的是下一轮的状态，绝不回写上一轮；SYSTEM 本身也不代表一次模型调用。
 */
export function createTurnSkillsResolver(entries: readonly HarnessSessionEntryDTO[]) {
  const skillsByTurn = new Map<string, SkillsState>()
  let openTurn: string | null = null
  let current: SkillsState
  for (const entry of entries) {
    if (entry.entryType === 'TURN_START') {
      openTurn = entry.entryId
      continue
    }
    if (entry.entryType === 'TURN_END') {
      openTurn = null
      continue
    }
    if (entry.entryType === 'SYSTEM') {
      current = applySystemEntry(entry, current)
      continue
    }
    if (openTurn !== null && current !== undefined && reachedModel(entry)) {
      skillsByTurn.set(openTurn, current)
    }
  }
  return (record: ThreadEventRecord): ThreadEventRecord => {
    const turnSkills = record.turnStartEntryId ? skillsByTurn.get(record.turnStartEntryId) : undefined
    return turnSkills === undefined ? record : { ...record, turnSkills }
  }
}
