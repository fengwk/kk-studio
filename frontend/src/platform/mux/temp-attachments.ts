import { daemonConnections, RegrantRequiredError, TargetChangedError, type DaemonTarget } from './daemon-connections'
import { TempFileError, queryTempUpload, uploadTempFile, type TempFileIntent, type TempFileResult } from './tempFile'
import { FileGrantError, type ApplicationEventManager } from '@/shared/app-events/manager'

type UploadIntent = Extract<TempFileIntent, { mode: 'upload' }>
type UploadTarget = Pick<UploadIntent, 'chatSpaceId' | 'environmentId' | 'cwd'> & (
  | { sessionId: string; createKey?: never }
  | { createKey: string; sessionId?: never }
)
export type TempAttachmentUpload = (
  operationId: string, file: File, onProgress: (fraction: number) => void, signal: AbortSignal, reconcile: boolean,
  onRoute?: (route: TempFileResult['route']) => void,
) => Promise<TempFileResult>

/** A retry queries the same operation; grants renew while the transfer is active. */
export function bindTempAttachmentUpload(
  events: Pick<ApplicationEventManager,
    'requestFileGrant' | 'maintainFileGrant' | 'openRelayStream' | 'exchangeP2pOffer'>,
  target: UploadTarget,
): TempAttachmentUpload {
  return async (operationId, file, progress, signal, reconcile, onRoute) => {
    signal.throwIfAborted()
    const intent: UploadIntent = { ...target, operationId, mode: 'upload' }
    for (let attempt = 0; ; attempt++) {
      signal.throwIfAborted()
      let daemon: DaemonTarget
      try {
        daemon = await events.requestFileGrant(intent, signal)
      } catch (error) {
        if (error instanceof FileGrantError) throw new TempFileError(error.status)
        throw error
      }
      signal.throwIfAborted()
      let stopMaintaining: () => void
      try {
        stopMaintaining = await events.maintainFileGrant(intent, signal)
      } catch (error) {
        if (error instanceof FileGrantError) throw new TempFileError(error.status)
        throw error
      }
      const connection = {
        openStream: (type: 'file', params: Uint8Array, priority: number, streamSignal?: AbortSignal) =>
          daemonConnections.openStream(daemon, type, params, priority, streamSignal, events),
      }
      try {
        if (reconcile) {
          try {
            return await queryTempUpload(connection, operationId, signal, onRoute)
          } catch (error) {
            if (!(error instanceof TempFileError) || error.status !== 'NOT_PUBLISHED') throw error
          }
        }
        signal.throwIfAborted()
        return await uploadTempFile(connection, operationId, file, (sent, size) => progress(size ? sent / size : 1), signal, onRoute)
      } catch (error) {
        if (attempt !== 0 || !(error instanceof RegrantRequiredError) || error instanceof TargetChangedError) throw error
        signal.throwIfAborted()
      } finally {
        stopMaintaining()
      }
    }
  }
}
