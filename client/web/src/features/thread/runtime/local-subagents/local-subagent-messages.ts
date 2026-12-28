import type { LocalSubagentToolDTO, LocalSubagentItemDTO } from '@/shared/api/generated/contracts'
import type { DialogueMessage, TextDialogueMessage, ToolDialogueMessage } from '../thread-timeline/thread-timeline-types'
import { parseNativeToolDetails } from '../thread-timeline/native-tool'

/** 过程内容按批保存：相邻的文字与思考拼回同一条消息，工具复用本机工具卡片。 */
export function localSubagentMessages(items: readonly LocalSubagentItemDTO[], running: boolean): DialogueMessage[] {
  const messages: DialogueMessage[] = []
  let speech: TextDialogueMessage | null = null
  for (const item of items) {
    if (item.tool) {
      speech = null
      messages.push(...toolMessages(item.index, item.tool, running))
      continue
    }
    // 文字之后重新开始思考，说明进入了下一次模型回复。
    if (!speech || (item.kind === 'THINKING' && speech.text)) {
      speech = { id: `subagent:${item.index}`, role: 'assistant', subjectEntryId: null, createdAt: 0, status: 'done', text: '' }
      messages.push(speech)
    }
    if (item.kind === 'THINKING') speech.thinking = (speech.thinking ?? '') + (item.text ?? '')
    else speech.text += item.text ?? ''
  }
  return messages
}

const resultStatus: Record<string, string> = { ok: 'SUCCEEDED', failed: 'FAILED', cancelled: 'CANCELLED' }

function toolMessages(index: number, tool: LocalSubagentToolDTO, running: boolean): ToolDialogueMessage[] {
  const ended = tool.state === 'ended'
  // 子 Agent 已结束而工具没有结果：结果没有保存或从未报告，不能显示为仍在运行。
  const invocationStatus = ended ? resultStatus[tool.result ?? ''] ?? 'UNKNOWN' : running ? 'RUNNING' : 'UNKNOWN'
  const failed = invocationStatus === 'FAILED'
  const id = `subagent:${index}`
  const call: ToolDialogueMessage = {
    id, callIdentity: id, cardKey: id, role: 'tool', phase: 'call', subjectEntryId: null, createdAt: 0,
    toolCallId: tool.callId, toolName: tool.tool, rendererKey: 'native', arguments: toolArguments(tool.input), contents: [],
    native: parseNativeToolDetails({
      kind: 'native.tool', action: tool.action, exitCode: tool.exitCode, fileChanges: tool.fileChanges,
      truncated: tool.output?.truncated, bytes: Number(tool.output?.bytes ?? 0), images: tool.output?.images,
    }) ?? undefined,
    status: failed ? 'error' : 'done', invocationStatus,
  }
  if (!ended) return [call]
  const text = tool.output?.text ?? ''
  return [call, {
    ...call, id: `${id}:result`, phase: 'result', contents: text ? [{ type: 'text', text }] : [],
    errorMessage: failed && text ? text : undefined,
  }]
}

/** 原生程序的参数可能是纯文本；工具卡片只接受 JSON 对象。 */
function toolArguments(input: string | null | undefined): string {
  if (!input) return '{}'
  try {
    const parsed: unknown = JSON.parse(input)
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) return input
  } catch { /* 纯文本 */ }
  return JSON.stringify({ input })
}
