import { parseJobStarted } from '../../thread-timeline/job-facts'
import { ToolContentView } from '@/features/thread/runtime/thread-panel/messages/ToolContentView'
import { ToolOutputViewport } from '@/features/thread/runtime/thread-panel/messages/ToolOutputViewport'
import { parseTaskArguments } from '@/features/thread/runtime/state/task-tool-parser'
import type { ToolRendererMessage, ToolRendererProps } from '@/platform/extensions/types'

/**
 * task renderer：调用正文展示 prompt；成功派发不重复展示确认正文，失败和未知结果保留原文。
 */
export function TaskToolRenderer({ message }: ToolRendererProps) {
  if (message.phase === 'call') {
    return <TaskToolCall message={message} />
  }
  return <TaskToolResult message={message} />
}

function TaskToolCall({ message }: { message: ToolRendererMessage }) {
  const args = parseTaskArguments(message.arguments)
  const hasParsedField = args.prompt != null || args.threadId != null
  return (
    <div className="task-tool-renderer">
      {args.prompt != null ? (
        <ToolOutputViewport bounded={false}>{args.prompt}</ToolOutputViewport>
      ) : null}
      {/* 没有可解析的 prompt 或 thread_id 时回退展示原始参数。 */}
      {!hasParsedField && message.arguments.trim() ? (
        <ToolOutputViewport bounded={false}>
          {message.arguments}
        </ToolOutputViewport>
      ) : null}
    </div>
  )
}

function TaskToolResult({ message }: { message: ToolRendererMessage }) {
  const isError = message.status === 'error' || Boolean(message.errorMessage)
  const receipt = isError ? null : parseJobStarted(message.details)
  if (receipt != null) {
    // 导航入口在宿主 Header 展示，不重复渲染派发确认正文。
    return null
  }
  // 失败或未知结果完整展示，不从自然语言推断任务状态。
  return (
    <div className="task-tool-renderer">
      <ToolContentView contents={message.contents} />
    </div>
  )
}
