import { request } from '@/shared/api/client'
import type { StoragePresignedUrlDTO } from '@/shared/api/generated/contracts'

export interface SessionResourceRequestOptions {
  signal?: AbortSignal
}

export interface SessionBlobUrls {
  original: string
  preview: string | null
  mediaType: string
}

/** Fetch a session-held resource through the authenticated same-origin stream. */
export function fetchSessionResource(
  sessionId: string,
  resourceId: string,
  download = false,
  signal?: AbortSignal,
): Promise<Blob> {
  return request(
    'GET /api/harness/sessions/{sessionId}/resources/{resourceId}',
    {
      path: { sessionId, resourceId },
      query: { download },
    },
    { signal },
  )
}

/** Sign the original object download URL for a session-held blob. */
export function getSessionBlobDownloadUrl(
  sessionId: string,
  blobId: string,
  options?: SessionResourceRequestOptions,
): Promise<StoragePresignedUrlDTO> {
  return request(
    'POST /api/harness/sessions/{sessionId}/blobs/{blobId}/download-url',
    { path: { sessionId, blobId } },
    { signal: options?.signal },
  )
}

/** Sign the derived preview URL for a session-held blob. */
export function getSessionBlobPreviewUrl(
  sessionId: string,
  blobId: string,
  options?: SessionResourceRequestOptions,
): Promise<StoragePresignedUrlDTO> {
  return request(
    'POST /api/harness/sessions/{sessionId}/blobs/{blobId}/preview-url',
    { path: { sessionId, blobId } },
    { signal: options?.signal },
  )
}

/** Resolve signed original and optional preview URLs for a session-held blob; rejects when the original fails. */
export async function resolveSessionBlobUrls(
  sessionId: string,
  blobId: string,
  options?: SessionResourceRequestOptions,
): Promise<SessionBlobUrls> {
  const [original, preview] = await Promise.all([
    getSessionBlobDownloadUrl(sessionId, blobId, options),
    getSessionBlobPreviewUrl(sessionId, blobId, options).catch(() => null),
  ])
  if (!original.url.trim() || !original.mediaType?.trim()) {
    throw new Error('session blob download URL is incomplete')
  }
  return {
    original: original.url,
    preview: preview?.url?.trim() || null,
    mediaType: original.mediaType,
  }
}
