import { beforeEach, describe, expect, it, vi } from 'vitest'
import { executeFetch, request } from '@/shared/api/client'
import {
  fetchFile,
  getFileDownloadUrl,
  getFilePreviewUrl,
  resolveFileUrls,
} from '@/shared/api/resource-service'

vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return { ...actual, request: vi.fn(), executeFetch: vi.fn() }
})

const fileToken = '12345678-1234-1234-1234-123456789abc'
const apiRequest = vi.mocked(request)

describe('resource-service', () => {
  beforeEach(() => {
    apiRequest.mockReset()
  })

  it('fetches same-origin file streams via the typed route', async () => {
    const blob = new Blob(['bytes'], { type: 'text/plain' })
    const controller = new AbortController()
    vi.mocked(executeFetch).mockResolvedValueOnce(blob)

    await expect(
      fetchFile(fileToken, true, controller.signal),
    ).resolves.toBe(blob)
    expect(executeFetch).toHaveBeenCalledWith(
      `/api/harness/files?fileToken=${fileToken}&download=true`,
      { signal: controller.signal, responseType: 'blob' },
    )
  })

  it('signs file download and preview URLs with AbortSignal forwarding', async () => {
    const presigned = {
      method: 'GET' as const,
      url: 'https://s3.test/orig',
      headers: {},
      expiresAt: 1786492800000,
      mediaType: 'image/png',
      sizeBytes: '64',
    }
    const controller = new AbortController()
    apiRequest.mockResolvedValue(presigned)

    await expect(
      getFileDownloadUrl(fileToken, { signal: controller.signal }),
    ).resolves.toEqual(presigned)
    expect(apiRequest).toHaveBeenCalledWith(
      'POST /api/harness/files/download-url',
      { query: { fileToken } },
      { signal: controller.signal },
    )

    await expect(
      getFilePreviewUrl(fileToken, { signal: controller.signal }),
    ).resolves.toEqual(presigned)
    expect(apiRequest).toHaveBeenCalledWith(
      'POST /api/harness/files/preview-url',
      { query: { fileToken } },
      { signal: controller.signal },
    )
  })

  it('resolves authoritative original and optional preview URLs for a file', async () => {
    apiRequest
      .mockResolvedValueOnce({
        method: 'GET',
        url: 'https://s3.test/orig',
        headers: {},
        expiresAt: 1786492800000,
        mediaType: 'image/png',
        sizeBytes: '64',
      })
      .mockRejectedValueOnce(new Error('no preview'))

    await expect(resolveFileUrls(fileToken)).resolves.toEqual({
      original: 'https://s3.test/orig',
      preview: null,
      mediaType: 'image/png',
    })
  })

  it('rejects when the original URL fails and tolerates preview failure', async () => {
    apiRequest.mockRejectedValueOnce(new Error('not found')).mockResolvedValueOnce({
      method: 'GET',
      url: 'https://s3.test/prev',
      headers: {},
      expiresAt: 1786492800000,
      mediaType: null,
      sizeBytes: null,
    })

    await expect(resolveFileUrls(fileToken)).rejects.toThrow('not found')
  })
})
