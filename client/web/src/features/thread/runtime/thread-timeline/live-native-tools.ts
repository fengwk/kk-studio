import type { HarnessActiveAssistantOutputDTO } from '@/shared/api/generated/contracts'
import type { DialogueMessage, ToolDialogueMessage } from './thread-timeline-types'
import { nativeToolCardKey, parseNativeToolDetails } from './native-tool'
import { decodeDurableToolResultContent, projectToolResultContent } from './tool-result-projection'

export function projectLiveNativeTools(
  messages: DialogueMessage[],
  output: HarnessActiveAssistantOutputDTO | null,
  durableKeys: ReadonlySet<string>,
): void {
  if (!output || (output.resultEntryId && messages.some((message) => message.subjectEntryId === output.resultEntryId))) return
  const existing = new Set(messages.flatMap((message) => message.role === 'tool' && message.phase === 'call' ? [message.cardKey] : []))
  for (const content of output.contents) {
    if (content.type !== 'tool' || !content.tool) continue
    const tool = content.tool
    const cardKey = nativeToolCardKey(output.turnStartEntryId, tool.toolCallId)
    if (durableKeys.has(cardKey) || existing.has(cardKey)) continue
    existing.add(cardKey)
    const decoded = decodeDurableToolResultContent({ detailsJson: tool.detailsJson,
      contents: tool.resultText == null ? [] : [{ type: 'text', text: tool.resultText }],
      error: tool.status != null && tool.status !== 'SUCCEEDED',
    })
    const native = parseNativeToolDetails(decoded.details) ?? undefined
    const failed = tool.status != null && tool.status !== 'SUCCEEDED'
    const call: ToolDialogueMessage = {
      id: cardKey, cardKey, callIdentity: cardKey, role: 'tool', phase: 'call', subjectEntryId: null,
      toolCallId: tool.toolCallId, toolName: tool.toolName, rendererKey: tool.rendererKey,
      arguments: tool.argumentsJson, contents: [], native,
      status: tool.status === null ? 'streaming' : failed ? 'error' : 'done',
      invocationStatus: tool.status ?? 'RUNNING', createdAt: output.createdAt,
    }
    messages.push(call)
    if (tool.status !== null) messages.push({ ...call, ...projectToolResultContent(decoded, tool.argumentsJson),
      id: `${cardKey}:result`, phase: 'result', details: decoded.details as Record<string, unknown> | undefined,
    })
  }
}
