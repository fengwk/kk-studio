import { useMemo, useState, type ReactNode } from 'react'
import type { HarnessJobDTO, LocalSubagentDTO } from '@/shared/api/generated/contracts'
import type { DialogueMessage } from '../thread-timeline/thread-timeline-types'
import { LocalSubagentContext } from './local-subagent-context'
import { useLocalSubagents } from './local-subagent-queries'
import { LocalSubagentView } from './LocalSubagentView'
import './local-subagent-view.css'

/** 为一个 Thread 的对话提供原生子 Agent 入口，并在原位逐层打开；对话保持挂载，返回时不丢状态。 */
export function LocalSubagentHost({ threadId, version, messages, jobs, controls, children }: {
  threadId: string
  version: string | undefined
  messages: readonly DialogueMessage[]
  jobs: readonly HarnessJobDTO[]
  /** 打开子 Agent 时对话被隐藏，待处理的审批必须在这里继续可见。 */
  controls?: ReactNode
  children: ReactNode
}) {
  const [opened, setOpened] = useState<{ threadId: string; stack: LocalSubagentDTO[] }>({ threadId, stack: [] })
  const stack = opened.threadId === threadId ? opened.stack : []
  const possible = useMemo(() => jobs.some(job => job.kind === 'SUBAGENT' && !job.childThreadId)
    || messages.some(mayStartSubagent), [jobs, messages])
  const items = useLocalSubagents(threadId, version, possible)
  const context = useMemo(() => ({
    items: items ?? [],
    open: (subagent: LocalSubagentDTO) => setOpened(previous => ({
      threadId, stack: [...(previous.threadId === threadId ? previous.stack : []), subagent],
    })),
  }), [items, threadId])
  const current = stack.at(-1)
  return <LocalSubagentContext.Provider value={context}>
    <div className="local-subagent-host" hidden={current != null}>{children}</div>
    {current ? <LocalSubagentView key={`${current.runId}:${current.subagentId}`} threadId={threadId} subagent={current} controls={controls}
      onBack={() => setOpened({ threadId, stack: stack.slice(0, -1) })} /> : null}
  </LocalSubagentContext.Provider>
}

/** 各家对启动子 Agent 的工具分类不一，未归类的本机工具也可能是；没有这类调用时不查询。 */
function mayStartSubagent(message: DialogueMessage): boolean {
  if (message.role === 'entry') return message.kind === 'notification' && message.notification.job?.kind === 'SUBAGENT'
  if (message.role !== 'tool' || message.rendererKey !== 'native') return false
  const kind = message.native?.action.kind
  return kind == null || kind === 'subagent' || kind === 'other'
}
