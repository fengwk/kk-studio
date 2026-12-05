import { sha256 } from '@noble/hashes/sha2.js'

/** Incrementally hash a file without buffering the complete upload in memory. */
export async function hashFileSha256(file: File): Promise<string> {
  const hash = sha256.create()
  const reader = file.stream().getReader()
  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) {
        break
      }
      hash.update(value)
    }
  } finally {
    reader.releaseLock()
  }

  return Array.from(hash.digest(), (byte) => byte.toString(16).padStart(2, '0')).join('')
}
