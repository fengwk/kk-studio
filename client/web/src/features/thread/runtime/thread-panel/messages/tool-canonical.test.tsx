import { render, screen, fireEvent } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { canonicalTool } from './tool-message-view'
import { displayPath } from './ToolWorkdirContext'
import { formatToolCallSummary } from './tool-display'
import { ToolMessageBlock } from './ToolMessageBlock'
import type { ToolDialogueMessage } from '../../thread-timeline/thread-timeline-types'
import type { NativeToolDetails } from '../../thread-timeline/native-tool'

const message: ToolDialogueMessage = { id: 'call', subjectEntryId: null, createdAt: 1, role: 'tool', phase: 'call', toolName: 'Original', rendererKey: 'native', toolCallId: 'call', arguments: '{"original":true}', contents: [], status: 'done' }
const native = (kind: NativeToolDetails['action']['kind']): NativeToolDetails => ({ action: { kind, target: '/repo/a', paths: ['a', 'b'], command: 'npm test', description: 'test' } })

describe('canonical native tools', () => {
  it.each(['run_command', 'read_file', 'edit_file', 'search', 'web', 'fetch', 'subagent', 'mcp', 'wait', 'other'] as const)('%s shares the existing tool path', (kind) => {
    const mapped = { run_command: 'shell', read_file: 'read', edit_file: 'edit', search: 'grep' }
    const result = canonicalTool({ ...message, native: native(kind) })
    expect(result.toolName).toBe(mapped[kind as keyof typeof mapped] ?? 'Original')
    if (kind === 'read_file') expect(JSON.parse(result.arguments)).toEqual({ path: '/repo/a', paths: ['a', 'b'] })
    if (kind === 'run_command') expect(JSON.parse(result.arguments)).toEqual({ command: 'npm test', description: 'test' })
  })
  it('keeps non-native and missing actions unchanged and prefers result actions', () => {
    expect(canonicalTool(message)).toEqual({ toolName: 'Original', arguments: message.arguments })
    expect(canonicalTool({ ...message, rendererKey: 'custom', native: native('read_file') }).toolName).toBe('Original')
    expect(canonicalTool(message, { ...message, native: native('search') }).toolName).toBe('grep')
  })
  it('shows native command exit failures while collapsed', () => {
    render(<ToolMessageBlock message={{ ...message, native: { ...native('run_command'), exitCode: 7 } }} />)
    expect(screen.getByText('命令退出码 7')).toBeVisible()
  })
  it('lists native file changes on expansion without a preparing diff', () => {
    const { container } = render(<ToolMessageBlock message={{ ...message, native: { ...native('edit_file'), fileChanges: [{ path: 'a', status: 'modified' }] } }} />)
    fireEvent.click(container.querySelector('button')!)
    expect(screen.getByText('modified a')).toBeVisible()
    expect(screen.queryByText('准备中')).not.toBeInTheDocument()
  })
})

describe('displayPath', () => {
  it.each([
    ['/a/b/c', '/a/b', 'c'], ['/a/b', '/a/b/', '.'], ['/a/bc', '/a/b', '/a/bc'], ['/A/b', '/a', '/A/b'],
    ['/a', '/', 'a'], ['relative/a', '/repo', 'relative/a'], ['/a', undefined, '/a'],
    ['C:\\Repo\\A.ts', 'c:/repo', 'A.ts'], ['C:/repo', 'C:\\repo\\', '.'], ['D:/repo/a', 'C:/repo', 'D:/repo/a'],
    ['\\\\Host\\Share\\Dir\\a', '//host/share/dir', 'a'], ['C:/a/bc', 'C:/a/b', 'C:/a/bc'], ['/a/../b', '/a', '/a/../b'],
  ])('%s under %s', (path, cwd, expected) => expect(displayPath(path, cwd)).toBe(expected))
})

describe('localized tool verbs', () => {
  it.each([
    ['read', 'Read', '读取'], ['write', 'Write', '写入'], ['edit', 'Edit', '编辑'], ['grep', 'Search', '搜索'], ['find', 'Find', '查找'],
    ['shell', '$', '$'], ['lsp_goto_definition', 'Go to definition', '跳转定义'], ['lsp_workspace_symbols', 'Find symbol', '查找符号'],
    ['lsp_java_decompile', 'Decompile', '反编译'], ['task', 'Delegate', '派发'], ['job_list', 'List jobs', '查看后台任务'],
    ['job_cancel', 'Cancel jobs', '停止后台任务'], ['ask_user', 'Ask', '提问'], ['compact', 'Compact context', '压缩上下文'],
    ['web', 'Web search', '搜索网页'], ['fetch', 'Open', '打开'], ['subagent', 'Delegate', '派发'], ['wait', 'Wait', '等待'], ['mcp', 'mcp', 'mcp'],
  ])('%s', (tool, en, zh) => {
    expect(formatToolCallSummary(tool, '{}', { locale: 'en-US' }).name).toBe(en)
    expect(formatToolCallSummary(tool, '{}', { locale: 'zh-CN' }).name).toBe(zh)
  })
  it('shortens display paths and multiline commands without changing arguments', () => {
    expect(formatToolCallSummary('read', '{"path":"/repo/a"}', { cwd: '/repo' }).detail).toBe('a')
    expect(formatToolCallSummary('read', '{"path":"resource://session/blob/image.png"}').detail).toBe('image.png')
    expect(formatToolCallSummary('shell', '{"command":"echo a\\necho b"}').text).toBe('$ echo a …')
    expect(formatToolCallSummary('task', '{"title":"Inspect","subagent_type":"explorer"}').detail).toBe('Inspect')
  })
})
