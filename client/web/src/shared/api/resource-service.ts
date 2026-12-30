import { executeFetch, request, url } from '@/shared/api/client'
import type { StoragePresignedUrlDTO } from '@/shared/api/generated/contracts'

export interface FileRequestOptions {
  signal?: AbortSignal
}

export interface FileUrls {
  original: string
  preview: string | null
  mediaType: string
}

/** Fetch a file through the authenticated same-origin stream. */
export function fetchFile(
  fileToken: string,
  download = false,
  signal?: AbortSignal,
): Promise<Blob> {
  return executeFetch<Blob>(url('GET /api/harness/files', { query: { fileToken, download } }), {
    signal, responseType: 'blob',
  })
}

/** Sign the original object download URL for a file. */
export function getFileDownloadUrl(
  fileToken: string,
  options?: FileRequestOptions,
): Promise<StoragePresignedUrlDTO> {
  return request(
    'POST /api/harness/files/download-url',
    { query: { fileToken } },
    { signal: options?.signal },
  )
}

/** Sign the derived preview URL for a file. */
export function getFilePreviewUrl(
  fileToken: string,
  options?: FileRequestOptions,
): Promise<StoragePresignedUrlDTO> {
  return request(
    'POST /api/harness/files/preview-url',
    { query: { fileToken } },
    { signal: options?.signal },
  )
}

/** Resolve signed original and optional preview URLs for a file; rejects when the original fails. */
export async function resolveFileUrls(
  fileToken: string,
  options?: FileRequestOptions,
): Promise<FileUrls> {
  const [original, preview] = await Promise.all([
    getFileDownloadUrl(fileToken, options),
    getFilePreviewUrl(fileToken, options).catch(() => null),
  ])
  if (!original.url.trim() || !original.mediaType?.trim()) {
    throw new Error('file download URL is incomplete')
  }
  return {
    original: original.url,
    preview: preview?.url?.trim() || null,
    mediaType: original.mediaType,
  }
}
