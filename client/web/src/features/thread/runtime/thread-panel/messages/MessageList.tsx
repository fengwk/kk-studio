import { AssistantMessageBlock } from '@/features/thread/runtime/thread-panel/messages/AssistantMessageBlock'
import { EntryMessageBlock } from '@/features/thread/runtime/thread-panel/messages/EntryMessageBlock'
import { MetaMessageBlock } from '@/features/thread/runtime/thread-panel/messages/MetaMessageBlock'
import { ModelAttemptFailureMessageBlock } from '@/features/thread/runtime/thread-panel/messages/ModelAttemptFailureMessageBlock'
import { ToolMessageBlock } from '@/features/thread/runtime/thread-panel/messages/ToolMessageBlock'
import { UserMessageBlock } from '@/features/thread/runtime/thread-panel/messages/UserMessageBlock'
import type { DialogueMessage, ToolDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { useOptionalApplicationContributions } from '@/platform/extensions/ApplicationContributionsContext'
import type { ApplicationContributions } from '@/platform/extensions/types'
import type { ReactNode } from 'react'

/** 将每条对话消息分派给对应的块组件。 */
export function MessageList({ messages }: { messages: DialogueMessage[] }) {
  const contributions = useOptionalApplicationContributions()
  const rendered: ReactNode[] = []
  for (const item of groupDialogueMessages(messages)) {
    if (item.kind === 'single') {
      rendered.push(renderSingleMessage(item.message, contributions))
      continue
    }
    const renderer = contributions?.toolRenderers.get(item.call.rendererKey)
    rendered.push(
      <ToolMessageBlock
        key={item.call.cardKey ?? item.call.id}
        message={item.call}
        result={item.result}
        renderer={renderer?.component}
      />,
    )
  }
  return <>{rendered}</>
}

function renderSingleMessage(
  message: DialogueMessage,
  contributions: ApplicationContributions | null,
): ReactNode {
  switch (message.role) {
    case 'user':
      return <UserMessageBlock key={message.id} message={message} />
    case 'assistant':
      return <AssistantMessageBlock key={message.id} message={message} />
    case 'model_attempt_failure':
      return <ModelAttemptFailureMessageBlock key={message.id} message={message} />
    case 'tool': {
      const renderer = contributions?.toolRenderers.get(message.rendererKey)
      return (
        <ToolMessageBlock
          key={message.id}
          message={message}
          renderer={renderer?.component}
        />
      )
    }
    case 'meta':
      return <MetaMessageBlock key={message.id} message={message} />
    case 'entry':
      return <EntryMessageBlock key={message.id} message={message} />
    default:
      return null
  }
}

function groupDialogueMessages(messages: DialogueMessage[]): Array<
  | { kind: 'single'; message: DialogueMessage }
  | { kind: 'tool'; call: ToolDialogueMessage; result?: ToolDialogueMessage }
> {
  const grouped: Array<
    | { kind: 'single'; message: DialogueMessage }
    | { kind: 'tool'; call: ToolDialogueMessage; result?: ToolDialogueMessage }
  > = []
  const pairedResults = indexPairedResults(messages)
  const consumed = new Set<string>()
  for (let index = 0; index < messages.length; index += 1) {
    const message = messages[index]
    if (message == null || consumed.has(message.id)) {
      continue
    }
    if (message.role !== 'tool') {
      grouped.push({ kind: 'single', message })
      continue
    }
    if (message.phase === 'call') {
      const result = pairedResults.get(index)
      if (result != null) {
        consumed.add(result.id)
      }
      grouped.push({ kind: 'tool', call: message, result })
      continue
    }
    grouped.push({ kind: 'single', message })
  }
  return grouped
}

function indexPairedResults(messages: DialogueMessage[]): Map<number, ToolDialogueMessage> {
  const nearestResults = new Map<string, ToolDialogueMessage>()
  const pairedResults = new Map<number, ToolDialogueMessage>()
  // 倒序预索引：每个 call 只取它之后的第一个匹配结果，不移动独立结果。
  for (let index = messages.length - 1; index >= 0; index -= 1) {
    const message = messages[index]
    if (message?.role !== 'tool' || (!message.callIdentity && !message.toolCallId)) {
      continue
    }
    // 与 sameToolCall 一致：严格身份与便携调用分开，且都匹配工具 ID 和 renderer。
    const key = JSON.stringify([message.callIdentity || '', message.toolCallId, message.rendererKey])
    if (message.phase === 'result') {
      nearestResults.set(key, message)
    } else if (message.phase === 'call') {
      const result = nearestResults.get(key)
      if (result != null) pairedResults.set(index, result)
    }
  }
  return pairedResults
}
