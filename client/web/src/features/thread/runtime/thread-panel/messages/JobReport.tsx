import type { JobKind } from '@/shared/api/generated/contracts'
import { SystemMessageBody } from './SystemMessageBody'
import { ToolOutputViewport } from './ToolOutputViewport'

/** 任务结果正文：命令输出按原样保留换行，子 Agent 报告按 Markdown 渲染。 */
export function JobReport({ kind, report }: { kind: JobKind; report: string | null }) {
  if (!report) return null
  return kind === 'SHELL'
    ? <ToolOutputViewport bounded={false}>{report}</ToolOutputViewport>
    : <SystemMessageBody content={report} />
}
