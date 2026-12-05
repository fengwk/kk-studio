import { afterEach, describe, expect, it, vi } from 'vitest'
import { hashFileSha256 } from '@/shared/lib/upload-hash'

function chunkedFile(chunks: Uint8Array[]): File {
  return {
    stream: () => new ReadableStream<Uint8Array>({
      start(controller) {
        for (const chunk of chunks) {
          controller.enqueue(chunk)
        }
        controller.close()
      },
    }),
  } as File
}

describe('hashFileSha256', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('incrementally hashes streamed chunks without Web Crypto subtle', async () => {
    const originalCrypto = globalThis.crypto
    vi.stubGlobal('crypto', {
      getRandomValues: originalCrypto.getRandomValues.bind(originalCrypto),
    })
    const file = chunkedFile([
      new TextEncoder().encode('a'),
      new TextEncoder().encode('b'),
      new TextEncoder().encode('c'),
    ])

    await expect(hashFileSha256(file)).resolves.toBe(
      'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad',
    )
  })

  it('hashes an empty stream', async () => {
    await expect(hashFileSha256(chunkedFile([]))).resolves.toBe(
      'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855',
    )
  })
})
