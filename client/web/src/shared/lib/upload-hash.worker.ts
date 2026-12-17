import { hashFileSha256 } from '@/shared/lib/upload-hash'

/**
 * 专用哈希 Worker：以流式 SHA-256 处理大文件，避免散列阻塞主线程，
 * 并且不依赖仅安全上下文可用的 Web Crypto subtle。
 */
const workerScope = self as unknown as Worker & {
  onmessage: ((event: MessageEvent<HashRequest>) => void) | null
}

interface HashRequest {
  requestId: string
  file: File
}

interface HashResponse {
  requestId: string
  sha256?: string
  error?: string
}

workerScope.onmessage = async (event: MessageEvent<HashRequest>) => {
  const { requestId, file } = event.data
  try {
    const sha256 = await hashFileSha256(file)
    workerScope.postMessage({ requestId, sha256 } satisfies HashResponse)
  } catch (error) {
    workerScope.postMessage({
      requestId,
      error: error instanceof Error ? error.message : String(error),
    } satisfies HashResponse)
  }
}

export {}
