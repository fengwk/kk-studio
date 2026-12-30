import { expect, it } from 'vitest'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'
import { buildThreadEventTimeline } from '@/test-support/thread-events.fixture'

let clock = 0
function entry(entryId: string, entryType: string, payload: unknown = {}): HarnessSessionEntryDTO {
  clock += 1
  return { sessionId: '1', entryId, parentEntryId: null, entryType, payload, createdAt: clock } as unknown as HarnessSessionEntryDTO
}
const turnStart = (id: string) => entry(id, 'TURN_START', { reason: 'USER_MESSAGE' })
const turnEnd = (id: string, outcome = 'COMPLETED') => entry(id, 'TURN_END', { outcome })
const user = (id: string) => entry(id, 'MESSAGE', { message: { role: 'USER', contents: [] } })
const assistant = (id: string) => entry(id, 'MESSAGE', { message: { role: 'ASSISTANT', contents: [] } })
const attemptFailure = (id: string) => entry(id, 'MODEL_ATTEMPT_FAILURE', {
  attempt: { attempt: 1, sequence: 0, text: '', thinking: '' },
  error: { code: 'TRANSIENT', message: 'failed' },
})
const assistantError = (id: string) => entry(id, 'ASSISTANT_ERROR', {
  error: { code: 'TURN_RESOLVE_FAILED', message: 'Turn planning failed before the model was invoked.' },
  attempt: null,
})
const system = (id: string, baseline: boolean, sections: string[], removedSections: string[] = []) =>
  entry(id, 'SYSTEM', { baseline, sections: sections.map(name => ({ name, bytes: 42 })), removedSections })

function build(entries: HarnessSessionEntryDTO[]) {
  return buildThreadEventTimeline({ entries, activeAssistantOutput: null, toolInvocations: [] })
}

function skillsByTurn(entries: HarnessSessionEntryDTO[]) {
  return Object.fromEntries(
    build(entries).filter(record => record.kind === 'TURN_START').map(record => [record.entryId, record.turnSkills]),
  )
}

const at = (entryId: string) => ({ sessionId: '1', entryId, bytes: 42 })

it('uses the SYSTEM section inserted before each TURN_START, including inherited, updated and removed skills', () => {
  expect(skillsByTurn([
    system('s1', true, ['1-role', '4-skills']),
    turnStart('t1'), user('u1'), assistant('a1'), turnEnd('e1'),
    turnStart('t2'), user('u2'), assistant('a2'), turnEnd('e2'),
    system('s3', false, ['1-role']),
    turnStart('t3'), user('u3'), assistant('a3'), turnEnd('e3'),
    system('s4', false, ['4-skills']),
    turnStart('t4'), user('u4'), assistant('a4'), turnEnd('e4'),
    system('s5', false, [], ['4-skills']),
    turnStart('t5'), user('u5'), assistant('a5'), turnEnd('e5'),
    system('s6', true, ['1-role']),
    turnStart('t6'), user('u6'), assistant('a6'), turnEnd('e6'),
  ])).toEqual({ t1: at('s1'), t2: at('s1'), t3: at('s1'), t4: at('s4'), t5: null, t6: null })
})

it('makes no claim for a turn that never reached the model or has no SYSTEM fact', () => {
  expect(skillsByTurn([
    turnStart('t0'), user('u0'), assistant('a0'), turnEnd('e0'),
    system('s1', true, ['4-skills']),
    turnStart('t1'), user('u1'), assistant('a1'), turnEnd('e1'),
    turnStart('t2'), user('u2'), turnEnd('e2'),
  ])).toEqual({ t0: undefined, t1: at('s1'), t2: undefined })
})

it('keeps Local turns on the SYSTEM inserted before their TURN_START across reused and reset sessions', () => {
  const entries = [
    // 新原生会话：LocalAgentDriver 把 baseline 插在 TURN_START 之前。
    system('s1', true, ['platform', '4-skills']),
    turnStart('t1'), user('u1'), assistant('a1'), turnEnd('e1'),
    // 复用原生会话：不写 SYSTEM，沿用当前 4-skills。
    turnStart('t2'), user('u2'), assistant('a2'), turnEnd('e2'),
    // 配置变化重开原生会话：新的 baseline 仍插在 TURN_START 之前。
    system('s3', true, ['platform', '4-skills']),
    turnStart('t3'), user('u3'), assistant('a3'), turnEnd('e3'),
    // 无技能的新 baseline：紧随的回合明确为 null，而不是沿用上一轮。
    system('s4', true, ['platform']),
    turnStart('t4'), user('u4'), assistant('a4'), turnEnd('e4'),
  ]
  const records = build(entries)
  expect(skillsByTurn(entries)).toEqual({ t1: at('s1'), t2: at('s1'), t3: at('s3'), t4: null })
  // 后续 baseline 不能回写已完成回合内的记录。
  expect(records.find(record => record.entryId === 'a1')?.turnSkills).toEqual(at('s1'))
  expect(records.find(record => record.entryId === 'a2')?.turnSkills).toEqual(at('s1'))
  expect(records.find(record => record.entryId === 'a3')?.turnSkills).toEqual(at('s3'))
})

it('keeps Builtin turns on SYSTEM deltas committed before each TURN_START', () => {
  const entries = [
    system('s1', true, ['1-role', '4-skills']),
    turnStart('t1'), user('u1'), attemptFailure('f1'), assistant('a1'), turnEnd('e1'),
    // BuiltinSystemContext.changesTo 产生的增量，由 TurnCommitter 插在下一轮 TURN_START 之前。
    system('s2', false, ['4-skills']),
    turnStart('t2'), user('u2'), assistant('a2'), turnEnd('e2'),
    system('s3', false, [], ['4-skills']),
    turnStart('t3'), user('u3'), assistant('a3'), turnEnd('e3'),
    system('s4', true, ['1-role']),
    turnStart('t4'), user('u4'), assistant('a4'), turnEnd('e4'),
  ]
  const records = build(entries)
  expect(skillsByTurn(entries)).toEqual({ t1: at('s1'), t2: at('s2'), t3: null, t4: null })
  expect(records.find(record => record.entryId === 'f1')?.turnSkills).toEqual(at('s1'))
  expect(records.find(record => record.entryId === 'a1')?.turnSkills).toEqual(at('s1'))
  expect(records.find(record => record.entryId === 'a2')?.turnSkills).toEqual(at('s2'))
})

it('leaves preparation-failed turns without skills instead of inheriting the previous turn or a later SYSTEM', () => {
  const entries = [
    system('s1', true, ['platform', '4-skills']),
    turnStart('t1'), user('u1'), assistant('a1'), turnEnd('e1'),
    // 规划失败：TurnCommitter 写入 candidate TURN_START + ASSISTANT_ERROR + FAILED TURN_END，但不写 SYSTEM。
    turnStart('t2'), user('u2'), assistantError('err2'), turnEnd('e2', 'FAILED'),
    // 下一轮 accepted 的 SYSTEM 插在 t3 的 TURN_START 之前，不能回写 t2 或 t1。
    system('s3', false, ['4-skills']),
    turnStart('t3'), user('u3'), assistant('a3'), turnEnd('e3'),
    // accepted 并写入 SYSTEM 后、未调用模型即失败：只属于失败轮，不能回写 t3。
    system('s4', true, ['platform']),
    turnStart('t4'), user('u4'), assistantError('err4'), turnEnd('e4', 'FAILED'),
    turnStart('t5'), user('u5'), assistant('a5'), turnEnd('e5'),
  ]
  const records = build(entries)
  expect(skillsByTurn(entries)).toEqual({
    t1: at('s1'), t2: undefined, t3: at('s3'), t4: undefined, t5: null,
  })
  expect(records.find(record => record.entryId === 'err2')?.turnSkills).toBeUndefined()
  expect(records.find(record => record.entryId === 'err4')?.turnSkills).toBeUndefined()
  expect(records.find(record => record.entryId === 'a1')?.turnSkills).toEqual(at('s1'))
  expect(records.find(record => record.entryId === 'a3')?.turnSkills).toEqual(at('s3'))
})

// 回合之间的 SYSTEM 展示下一轮的序号与技能；下一轮未开始时不算作上一轮。
it('attributes a SYSTEM written between turns to the next turn only', () => {
  const entries = [
    system('s1', true, ['4-skills']),
    turnStart('t1'), user('u1'), assistant('a1'), turnEnd('e1'),
    system('s2', true, ['4-skills']),
    turnStart('t2'), user('u2'), assistant('a2'), turnEnd('e2'),
    system('s3', false, ['4-skills']),
  ]
  const records = Object.fromEntries(build(entries).map(record => [record.entryId, record]))
  expect(records.s2).toMatchObject({ turnStartEntryId: 't2', turnNumber: 2, turnSkills: at('s2') })
  expect(records.s1).toMatchObject({ turnStartEntryId: 't1', turnNumber: 1 })
  expect(records.s3).toMatchObject({ turnStartEntryId: null, turnNumber: 0 })
  expect(records.s3?.turnSkills).toBeUndefined()
})

// 中止的回答说明模型已经被调用。
it('reports the skills of a turn whose answer was aborted', () => {
  expect(skillsByTurn([
    system('s1', true, ['4-skills']),
    turnStart('t1'), user('u1'), entry('x1', 'ASSISTANT_ABORTED', { message: { role: 'ASSISTANT', contents: [] } }),
    turnEnd('e1', 'CANCELLED'),
  ])).toEqual({ t1: at('s1') })
})

it.each([[1, 'partial'], [0, '']] as const)('attributes terminal failure skills only with stream progress (%i)', (sequence, text) => {
  const skills = skillsByTurn([
    system('1', true, ['4-skills']), turnStart('2'), user('3'),
    entry('4', 'ASSISTANT_ERROR', { attempt: { attempt: 1, sequence, text, thinking: '' }, error: { code: 'INVALID_RESPONSE', message: 'failed' } }),
    turnEnd('5', 'FAILED'),
  ])
  expect(skills['2']).toEqual(sequence ? at('1') : undefined)
})
