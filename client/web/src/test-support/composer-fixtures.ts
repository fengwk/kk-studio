import { screen, waitFor } from '@testing-library/react'
import { expect, vi } from 'vitest'
import type { ComposerPart } from '@/features/thread/composer'
import type { TempAttachmentUpload } from '@/platform/app-events/temp-attachments'
import { TempFileError, type TempFileRoute } from '@/platform/mux/tempFile'

export function draftText(parts: ComposerPart[]): string {
  return parts.map((part) => (part.type === 'text' ? part.text : '')).join('')
}

export function fileOf(name: string, type: string, size = 128): File {
  return new File([new Uint8Array(size)], name, { type })
}

/** 模拟临时附件上传契约，失败次数与路由可供测试控制。 */
export function fakeTempUpload(overrides: {
  upload?: TempAttachmentUpload
  failTimes?: number
  failError?: Error
  route?: TempFileRoute
} = {}) {
  let counter = 0
  let failures = overrides.failTimes ?? 0
  const tempUpload = vi.fn<TempAttachmentUpload>(
    async (operationId, file, onProgress, signal, reconcile, onRoute) => {
      if (overrides.upload) {
        return await overrides.upload(operationId, file, onProgress, signal, reconcile, onRoute)
      }
      if (failures > 0) {
        failures -= 1
        throw overrides.failError ?? new TempFileError('OFFLINE')
      }
      counter += 1
      const route = overrides.route ?? 'P2P'
      onRoute?.(route)
      onProgress(1)
      return { receiptId: String(counter), route }
    },
  )
  return { tempUpload }
}

export function partsSnapshot(): Array<Record<string, unknown>> {
  const raw = JSON.parse(screen.getByTestId('parts').textContent ?? '[]') as ComposerPart[]
  return raw.map((part) => {
    if (part.type === 'text') {
      return { type: 'text', text: part.text }
    }
    if (part.type === 'attachment') {
      return { type: 'attachment', localId: part.localId, filename: part.filename }
    }
    return { type: 'resource', fileToken: part.fileToken, name: part.name }
  })
}

export async function waitForIdleUploads() {
  await waitFor(() => expect(screen.queryByText(/上传中…/)).not.toBeInTheDocument())
}
