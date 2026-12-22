import { isRecord } from '@/shared/lib/value'

const kinds = ['run_command', 'read_file', 'edit_file', 'search', 'web', 'fetch', 'subagent', 'mcp', 'wait', 'other'] as const
export interface NativeToolDetails {
  action: { kind: typeof kinds[number]; target?: string; paths?: string[]; command?: string; description?: string }
  exitCode?: number
  fileChanges?: { path: string; status: string }[]
  truncated?: boolean
  bytes?: number
  images?: number
}

export function parseNativeToolDetails(details: unknown): NativeToolDetails | null {
  if (!isRecord(details) || details.kind !== 'native.tool' || !isRecord(details.action)
    || typeof details.action.kind !== 'string') return null
  const rawAction = details.action
  const action: NativeToolDetails['action'] = {
    kind: kinds.find((kind) => kind === rawAction.kind) ?? 'other',
  }
  for (const key of ['target', 'command', 'description'] as const) {
    if (typeof details.action[key] === 'string') action[key] = details.action[key]
  }
  if (Array.isArray(details.action.paths) && details.action.paths.every((path) => typeof path === 'string')) {
    action.paths = details.action.paths
  }
  const result: NativeToolDetails = { action }
  if (Number.isSafeInteger(details.exitCode)) result.exitCode = details.exitCode as number
  if (Number.isSafeInteger(details.bytes) && Number(details.bytes) >= 0) result.bytes = details.bytes as number
  if (typeof details.truncated === 'boolean') result.truncated = details.truncated
  if (Number.isSafeInteger(details.images) && Number(details.images) >= 0) result.images = details.images as number
  if (Array.isArray(details.fileChanges) && details.fileChanges.every((file) =>
    isRecord(file) && typeof file.path === 'string' && typeof file.status === 'string')) {
    result.fileChanges = details.fileChanges as NativeToolDetails['fileChanges']
  }
  return result
}

export function nativeToolCardKey(turnStartEntryId: string, toolCallId: string): string {
  return `native-tool:${turnStartEntryId}:${toolCallId}`
}
