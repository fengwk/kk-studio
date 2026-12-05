import {
  createResourcePart,
  createTextPart,
  hasMessageContent,
  partsToMessageContents,
  type ComposerPart,
  type ImageInputTier,
} from '@/features/thread/composer/composer-parts'
import type { HarnessUserMessageContentDTO } from '@/shared/api/generated/contracts'
import { hasExactKeys, isRecord } from '@/shared/lib/value'

const STORAGE_PREFIX = 'kk-studio.composer-draft:'

function composerDraftStorageKey(scope: string): string {
  return `${STORAGE_PREFIX}${scope}`
}

/**
 * 仅持久化文字和 durable resource 的引用。附件依赖页面内的上传注册表，
 * 资源预览按需解析；两者都不写入正文草稿。
 */
export function storeComposerDraft(
  scope: string,
  parts: ComposerPart[],
  storage: Storage = localStorage,
): void {
  if (!scope) {
    return
  }
  const persistable = parts.filter((part) => part.type !== 'attachment')
  try {
    if (!hasMessageContent(persistable)) {
      storage.removeItem(composerDraftStorageKey(scope))
      return
    }
    storage.setItem(
      composerDraftStorageKey(scope),
      JSON.stringify({
        parts: persistable.map((part) => {
          if (part.type === 'text') {
            return { type: 'text', text: part.text }
          }
          return {
            type: 'resource',
            blobId: part.blobId,
            name: part.name,
            ...(part.imageTier ? { imageTier: part.imageTier } : {}),
          }
        }),
      }),
    )
  } catch {
    // quota/set 失败时清理存储键，避免刷新后恢复出损坏或陈旧草稿。
    try {
      storage.removeItem(composerDraftStorageKey(scope))
    } catch {
      // localStorage 可能被浏览器策略整体禁用；草稿仍保留在 React 状态中。
    }
  }
}

/** 发送确认后只清理匹配的可持久化正文，保留其他标签页的后续编辑。 */
export function clearSentComposerDraft(
  scope: string,
  message: HarnessUserMessageContentDTO[],
  storage: Storage = localStorage,
): void {
  if (!scope) {
    return
  }
  const sent = message.filter((part) => part.type === 'TEXT' || part.type === 'RESOURCE').map((part) => (
    part.type === 'TEXT'
      ? { type: 'TEXT', text: part.text }
      : { type: 'RESOURCE', blobId: part.blobId, name: part.name, ...(part.imageTier ? { imageTier: part.imageTier } : {}) }
  ))
  const stored = partsToMessageContents(loadStoredComposerDraft(scope, storage))
  if (JSON.stringify(stored) !== JSON.stringify(sent)) {
    return
  }
  try {
    storage.removeItem(composerDraftStorageKey(scope))
  } catch {
    // localStorage 清理是 best-effort。
  }
}

function loadStoredComposerDraft(
  scope: string,
  storage: Storage = localStorage,
): ComposerPart[] {
  if (!scope) {
    return []
  }
  try {
    const key = composerDraftStorageKey(scope)
    const raw = storage.getItem(key)
    if (raw == null) {
      return []
    }
    const { parts, hadPreview } = parseStoredDraft(raw)
    if (!hasMessageContent(parts)) {
      storage.removeItem(key)
      return []
    }
    if (hadPreview) {
      storeComposerDraft(scope, parts, storage)
    }
    return parts
  } catch {
    try {
      storage.removeItem(composerDraftStorageKey(scope))
    } catch {
      // localStorage 可能被浏览器策略整体禁用。
    }
    return []
  }
}

export function restoreComposerDraft(
  scope: string,
  preferred: ComposerPart[],
  storage: Storage = localStorage,
): ComposerPart[] {
  return hasMessageContent(preferred)
    ? preferred
    : loadStoredComposerDraft(scope, storage)
}

function parseStoredDraft(raw: string): { parts: ComposerPart[]; hadPreview: boolean } {
  const parsed: unknown = JSON.parse(raw)
  if (!isRecord(parsed) || !Array.isArray(parsed.parts)) {
    throw new Error('invalid composer draft')
  }
  if (!hasExactKeys(parsed, ['parts'])) {
    throw new Error('invalid composer draft fields')
  }
  let hadPreview = false
  const parts = parsed.parts.map((part) => {
    if (!isRecord(part) || typeof part.type !== 'string') {
      throw new Error('invalid composer draft part')
    }
    if (part.type === 'text') {
      if (!hasExactKeys(part, ['type', 'text']) || typeof part.text !== 'string') {
        throw new Error('invalid text draft part')
      }
      return createTextPart(part.text)
    }
    if (part.type === 'resource') {
      if (
        !hasOnlyKeys(part, ['type', 'blobId', 'name', 'preview', 'imageTier'])
        || typeof part.blobId !== 'string'
        || !part.blobId.trim()
        || typeof part.name !== 'string'
        || !part.name.trim()
        || (part.preview !== undefined && typeof part.preview !== 'string')
        || (part.imageTier !== undefined
          && part.imageTier !== '720P'
          && part.imageTier !== '1080P'
          && part.imageTier !== 'ORIGINAL')
      ) {
        throw new Error('invalid resource draft part')
      }
      hadPreview ||= part.preview !== undefined
      return createResourcePart(part.blobId, part.name, undefined, part.imageTier)
    }
    throw new Error('unknown composer draft part')
  })
  return { parts, hadPreview }
}

function hasOnlyKeys(record: Record<string, unknown>, keys: string[]): boolean {
  const allowed = new Set(keys)
  return Object.keys(record).every((key) => allowed.has(key))
}

export interface StoredUnknownUpload {
  localId: string
  uploadId: string
  filename: string
  mediaType: string
  sizeBytes: number
  sha256: string | null
  imageTier?: ImageInputTier
  originalWidth?: number
  originalHeight?: number
  storedWidth?: number
  storedHeight?: number
}

function isPositiveInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isInteger(value) && value > 0
}

function unknownUploadsStorageKey(scope: string): string {
  return `${STORAGE_PREFIX}${scope}:unknown-uploads`
}

function safeResolveStorage(explicit?: Storage): Storage {
  if (explicit) {
    return explicit
  }
  if (typeof window !== 'undefined' && window.localStorage) {
    return window.localStorage
  }
  throw new Error('localStorage is not available in current environment')
}

/**
 * 确保存储写入并进行 readback 校验；若存储满额（QuotaExceededError）或写入失败，
 * 严格 fail closed 抛出异常，绝不吞错，更绝不在 catch 中 removeItem 误删已有数据。
 */
export function storeUnknownUploads(
  scope: string,
  uploads: StoredUnknownUpload[],
  explicitStorage?: Storage,
): void {
  if (!scope) {
    return
  }
  const storage = safeResolveStorage(explicitStorage)
  const key = unknownUploadsStorageKey(scope)
  if (uploads.length === 0) {
    storage.removeItem(key)
    return
  }
  const serialized = JSON.stringify({ uploads })
  storage.setItem(key, serialized)
  // Readback 确保存储落盘一致性
  const readback = storage.getItem(key)
  if (readback !== serialized) {
    throw new Error(`Failed to persist unknown uploads for scope "${scope}": readback verification failed`)
  }
}

/**
 * 读取当前 scope 的未知上传。若读取抛错（例如 SecurityError），绝不吞成空数组
 * 误删已有数据，确保调用方知晓持久化层不可读。
 */
export function loadUnknownUploads(
  scope: string,
  explicitStorage?: Storage,
): StoredUnknownUpload[] {
  if (!scope) {
    return []
  }
  let storage: Storage
  try {
    storage = safeResolveStorage(explicitStorage)
  } catch {
    return []
  }
  const key = unknownUploadsStorageKey(scope)
  const raw = storage.getItem(key)
  if (!raw) {
    return []
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(raw)
  } catch {
    // 明确的损坏 JSON 数据：清理坏数据以避免后续无法解析
    try {
      storage.removeItem(key)
    } catch {
      // ignore
    }
    return []
  }
  if (!isRecord(parsed) || !Array.isArray(parsed.uploads)) {
    try {
      storage.removeItem(key)
    } catch {
      // ignore
    }
    return []
  }
  const validated: StoredUnknownUpload[] = []
  for (const item of parsed.uploads) {
    if (
      isRecord(item)
      && typeof item.localId === 'string' && item.localId.trim()
      && typeof item.uploadId === 'string' && item.uploadId.trim()
      && typeof item.filename === 'string' && item.filename.trim()
      && typeof item.mediaType === 'string'
      && typeof item.sizeBytes === 'number' && Number.isSafeInteger(item.sizeBytes) && item.sizeBytes >= 0
      && (item.sha256 === null || typeof item.sha256 === 'string')
      && (item.imageTier === undefined
        || item.imageTier === '720P'
        || item.imageTier === '1080P'
        || item.imageTier === 'ORIGINAL')
      && (item.originalWidth === undefined || isPositiveInteger(item.originalWidth))
      && (item.originalHeight === undefined || isPositiveInteger(item.originalHeight))
      && (item.storedWidth === undefined || isPositiveInteger(item.storedWidth))
      && (item.storedHeight === undefined || isPositiveInteger(item.storedHeight))
      && ((item.originalWidth === undefined
        && item.originalHeight === undefined
        && item.storedWidth === undefined
        && item.storedHeight === undefined)
        || (item.originalWidth !== undefined
          && item.originalHeight !== undefined
          && item.storedWidth !== undefined
          && item.storedHeight !== undefined))
    ) {
      validated.push({
        localId: item.localId,
        uploadId: item.uploadId,
        filename: item.filename,
        mediaType: item.mediaType,
        sizeBytes: item.sizeBytes,
        sha256: item.sha256,
        ...(item.imageTier ? { imageTier: item.imageTier } : {}),
        ...(typeof item.originalWidth === 'number' ? { originalWidth: item.originalWidth } : {}),
        ...(typeof item.originalHeight === 'number' ? { originalHeight: item.originalHeight } : {}),
        ...(typeof item.storedWidth === 'number' ? { storedWidth: item.storedWidth } : {}),
        ...(typeof item.storedHeight === 'number' ? { storedHeight: item.storedHeight } : {}),
      })
    }
  }
  return validated
}

/**
 * 将处于完成前在途（in-flight）的未知上传按 identity 原子合并至当前 scope 列表。
 * Fail-Closed：若存储失败或满额（QuotaExceededError），直接抛出异常，
 * 阻止调用方发起 completeUpload！
 */
export function persistPendingUnknownUpload(
  scope: string,
  upload: StoredUnknownUpload,
  explicitStorage?: Storage,
): void {
  if (!scope) {
    return
  }
  const current = loadUnknownUploads(scope, explicitStorage)
  const remaining = current.filter(
    (item) => item.localId !== upload.localId && item.uploadId !== upload.uploadId,
  )
  remaining.push(upload)
  storeUnknownUploads(scope, remaining, explicitStorage)
}

/**
 * 仅移除已确认/取消的单个 identity (localId 或 uploadId)，保留同 scope 其它未知条目。
 */
export function removeStoredUnknownUpload(
  scope: string,
  identity: string,
  explicitStorage?: Storage,
): void {
  if (!scope || !identity) {
    return
  }
  try {
    const current = loadUnknownUploads(scope, explicitStorage)
    const remaining = current.filter(
      (item) => item.localId !== identity && item.uploadId !== identity,
    )
    storeUnknownUploads(scope, remaining, explicitStorage)
  } catch {
    // 移除为 best-effort
  }
}
