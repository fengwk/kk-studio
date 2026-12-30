import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { isRecord } from '@/shared/lib/value'

interface TaskToolArguments {
  title: string | null
  subagentType: string | null
  prompt: string | null
  threadId: string | null
}

/**
 * 解析 task 调用参数 JSON（后端 TaskTool.parseArguments 的只读投影）：
 * title / subagent_type / thread_id 可选，续接可省略 subagent_type。
 * 使用规范字段名解析。
 */
export function parseTaskArguments(json: string): TaskToolArguments {
  let value: unknown
  try {
    value = JSON.parse(json)
  } catch {
    return { title: null, subagentType: null, prompt: null, threadId: null }
  }
  if (!isRecord(value)) {
    return { title: null, subagentType: null, prompt: null, threadId: null }
  }
  return {
    title: nonBlankString(value.title),
    subagentType: nonBlankString(value.subagent_type),
    prompt: nonBlankString(value.prompt),
    threadId: isCanonicalPositiveSigned64(value.thread_id) ? value.thread_id : null,
  }
}

function nonBlankString(value: unknown): string | null {
  return typeof value === 'string' && value.trim().length > 0 ? value.trim() : null
}
