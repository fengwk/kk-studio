import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { isRecord } from '@/shared/lib/value'

interface TaskToolArguments {
  title: string | null
  subagentType: string | null
  prompt: string | null
  threadId: string | null
  maxTurns: number | null
}

/**
 * 解析 task 调用参数 JSON（后端 TaskTool.parseArguments 的只读投影）：
 * title / subagent_type / thread_id / max_turns 可选，续接可省略 subagent_type。
 * 使用规范字段名解析。
 * 非数字的 max_turns 直接丢弃为 null，绝不 Number() 强转。
 */
export function parseTaskArguments(json: string): TaskToolArguments {
  let value: unknown
  try {
    value = JSON.parse(json)
  } catch {
    return { title: null, subagentType: null, prompt: null, threadId: null, maxTurns: null }
  }
  if (!isRecord(value)) {
    return { title: null, subagentType: null, prompt: null, threadId: null, maxTurns: null }
  }
  return {
    title: nonBlankString(value.title),
    subagentType: nonBlankString(value.subagent_type),
    prompt: nonBlankString(value.prompt),
    threadId: isCanonicalPositiveSigned64(value.thread_id) ? value.thread_id : null,
    maxTurns: positiveInteger(value.max_turns),
  }
}

function positiveInteger(value: unknown): number | null {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0
    ? value
    : null
}

function nonBlankString(value: unknown): string | null {
  return typeof value === 'string' && value.trim().length > 0 ? value.trim() : null
}
