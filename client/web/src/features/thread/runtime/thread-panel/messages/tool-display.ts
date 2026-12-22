import type { AppLocale } from '@/shared/i18n'
import { chatCatalog } from '@/shared/i18n/catalogs/chat'
import { displayPath } from './ToolWorkdirContext'
import {
  parseToolArguments,
  type ParsedToolArguments,
} from '@/features/thread/runtime/thread-panel/messages/tool-previews'
import { isRecord } from '@/shared/lib/value'

export const LOCALIZED_TOOL_VERBS = ['read', 'write', 'edit', 'grep', 'find', 'lsp_goto_definition', 'lsp_workspace_symbols', 'lsp_java_decompile', 'task', 'job_list', 'job_cancel', 'ask_user', 'compact', 'web', 'fetch', 'subagent', 'wait'] as const

/** 工具卡片 Header 的单行摘要；detail 为已知工具的紧凑参数或未知工具的紧凑 JSON。 */
export interface ToolCallSummary {
  name: string
  title?: string
  detail: string
  text: string
}

/**
 * 将工具参数压缩成单行标题；未知工具回退为紧凑 JSON。
 *
 * 紧凑 JSON 由规范值直接序列化：不改变字符串内容，不丢弃 false/0/空值，
 * 也不补充未传入的默认值。超长值由 Header 的换行与 overflow-wrap 承载。
 */
export function formatToolCallSummary(
  toolName: string,
  rawArguments: string,
  options?: { expanded?: boolean; locale?: AppLocale; cwd?: string },
): ToolCallSummary {
  const rawName = toolName.trim() || 'Tool'
  const normalizedName = rawName.toLowerCase()
  const key = `ai.runtime.tool.verb.${normalizedName}`
  const name = normalizedName === 'shell' ? '$' : LOCALIZED_TOOL_VERBS.some(verb => verb === normalizedName)
    ? chatCatalog[key as keyof typeof chatCatalog][options?.locale ?? 'en-US'] : rawName
  const parsed = parseToolArguments(rawArguments)
  const values = { ...parsed.values }
  if (typeof values.path === 'string') {
    values.path = values.path.startsWith('resource://') ? values.path.split('/').filter(Boolean).at(-1) : displayPath(values.path, options?.cwd)
  }
  const detail = formatKnownToolDetail(normalizedName, values, options?.expanded === true)
    ?? formatRawArguments(parsed, rawArguments)
  return {
    name,
    ...(parsed.values.path !== values.path && typeof parsed.values.path === 'string'
      ? { title: `${name} ${detail}\n${parsed.values.path}` } : {}),
    detail,
    text: detail ? `${name} ${detail}` : name,
  }
}

function formatKnownToolDetail(
  toolName: string,
  values: Record<string, unknown>,
  expanded: boolean,
): string | null {
  switch (toolName) {
    case 'read':
      return withOptions(pathWithWorkdir(values), [
        ['offset', values.offset],
        ['limit', values.limit],
      ])
    case 'write':
      return pathWithWorkdir(values)
    case 'edit':
      return editSummary(values)
    case 'shell': {
      const command = stringField(values.command)
      if (!command) {
        return null
      }
      return withOptions(`${command.split(/\r?\n/)[0]}${/\r?\n/.test(command) ? ' …' : ''}${workdirSuffix(values)}`, [
        ['timeout_seconds', values.timeout_seconds],
      ])
    }
    case 'grep': {
      const pattern = stringField(values.pattern)
      const path = stringField(values.path)
      if (!pattern && !path) {
        return null
      }
      const base = `${JSON.stringify(pattern)} in ${path || '.'}${fromWorkdirSuffix(values)}`
      return withOptions(base, [
        ['include', values.include],
        ['ignore_case', values.ignore_case === true ? true : undefined],
        ['literal', values.literal === true ? true : undefined],
        ['limit', values.limit],
        ['timeout_seconds', values.timeout_seconds],
      ])
    }
    case 'find': {
      const glob = stringField(values.pattern)
      const path = stringField(values.path)
      if (!glob || !path) {
        return null
      }
      return withOptions(`${glob} in ${path}`, [
        ['limit', values.limit],
        ['timeout_seconds', values.timeout_seconds],
      ])
    }
    case 'lsp_goto_definition':
      return withOptions(pathWithWorkdir(values), [
        ['line', values.line],
        ['character', values.character],
      ])
    case 'lsp_workspace_symbols': {
      const base = pathWithWorkdir(values)
      const query = stringField(values.query)
      return withOptions(`${base}${query ? ` ${JSON.stringify(query)}` : ''}`.trim(), [
        ['limit', values.limit],
      ])
    }
    case 'lsp_java_decompile': {
      const base = pathWithWorkdir(values)
      const target = stringField(values.target)
      return `${base}${target ? ` ${JSON.stringify(target)}` : ''}`.trim()
    }
    case 'job_list':
    case 'job_cancel':
    case 'compact':
    case 'wait':
    case 'ask_user':
      // 问题/选项/答案整体下移到只读记录，Header 只保留工具名。
      return ''
    case 'web':
    case 'fetch': return stringField(values.target) || stringField(values.query) || stringField(values.url)
    case 'subagent': return stringField(values.description) || stringField(values.target)
    case 'task': {
      const subagentType = stringField(values.title) || stringField(values.subagent_type)
      const options: Array<[string, unknown]> = [['max_turns', values.max_turns]]
      // 收起时由 Header 操作「查看执行」承载目标，不展示完整 thread_id；
      // 展开后仍保留原始参数供核对。
      if (expanded) {
        options.push(['thread_id', values.thread_id])
      }
      return withOptions(subagentType, options)
    }
    default:
      return null
  }
}

function formatRawArguments(parsed: ParsedToolArguments, rawArguments: string): string {
  if (!rawArguments.trim()) {
    return ''
  }
  if (parsed.complete) {
    return JSON.stringify(parsed.values)
  }
  return rawArguments
}

/**
 * edit 的 Header 只描述目标与变更规模：单条修改带上 replace_all 旗标，
 * 多条时给出总数，并把「任一条整体替换」显示在同一个方括号里。
 */
function editSummary(values: Record<string, unknown>): string {
  const base = pathWithWorkdir(values)
  const edits = Array.isArray(values.edits) ? values.edits : []
  const replaceAll = edits.some((entry) => isRecord(entry) && entry.replace_all === true)
  if (edits.length <= 1) {
    return replaceAll ? `${base} [replace_all]` : base
  }
  const scale = `${edits.length} changes${replaceAll ? ', replace_all' : ''}`
  return `${base} [${scale}]`
}

function pathWithWorkdir(values: Record<string, unknown>): string {
  const path = stringField(values.path)
  if (!path) {
    return ''
  }
  return `${path}${workdirSuffix(values)}`
}

function workdirSuffix(values: Record<string, unknown>): string {
  const workdir = stringField(values.workdir)
  return workdir ? ` in ${workdir}` : ''
}

function fromWorkdirSuffix(values: Record<string, unknown>): string {
  const workdir = stringField(values.workdir)
  return workdir ? ` from ${workdir}` : ''
}

function withOptions(
  base: string,
  options: Array<[string, unknown]>,
): string {
  const visible = options
    .filter(([, value]) => value !== undefined && value !== null && value !== false)
    .map(([name, value]) => value === true ? name : `${name}=${String(value)}`)
  if (visible.length === 0) {
    return base
  }
  return `${base} [${visible.join(' ')}]`.trim()
}

function stringField(value: unknown): string {
  return typeof value === 'string' ? value : ''
}
