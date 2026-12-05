import { TempFileError, queryTempUpload, uploadTempFile, type TempFileIntent } from '@/platform/mux/tempFile'
import type { ApplicationEventManager } from '@/shared/app-events/manager'

type UploadIntent = Extract<TempFileIntent, { mode: 'upload' }>
type UploadTarget = Pick<UploadIntent, 'chatSpaceId' | 'environmentId' | 'cwd'> & (
  | { sessionId: string; createRequestHash?: never }
  | { createRequestHash: string; sessionId?: never }
)
export type TempAttachmentUpload = (
  operationId: string, file: File, onProgress: (fraction: number) => void, signal: AbortSignal, reconcile: boolean,
) => Promise<string>

/** A retry first queries the prior operation; it never blindly re-uploads after a lost result. */
export function bindTempAttachmentUpload(
  events: Pick<ApplicationEventManager, 'openRelay'>, target: UploadTarget,
): TempAttachmentUpload {
  return async (operationId, file, progress, signal, reconcile) => {
    signal.throwIfAborted()
    const session = await events.openRelay({ ...target, operationId, mode: 'upload' })
    const close = () => session.close()
    signal.addEventListener('abort', close, { once: true })
    try {
      signal.throwIfAborted()
      if (reconcile) {
        try {
          return await queryTempUpload(session, operationId)
        } catch (error) {
          if (!(error instanceof TempFileError) || error.status !== 'NOT_PUBLISHED') throw error
        }
      }
      signal.throwIfAborted()
      return await uploadTempFile(session, operationId, file, (sent, size) => progress(size ? sent / size : 1))
    } finally {
      signal.removeEventListener('abort', close)
      session.close()
    }
  }
}
