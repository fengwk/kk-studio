// @vitest-environment node

import { createConnection } from 'node:net'
import { expect, it } from 'vitest'
import { openRelay, relayPublicKey } from './relay'
import { MuxSession } from './session'
import { queryTempUpload, readTempFile, uploadTempFile } from './tempFile'

function required(name: string): string {
  const value = process.env[name]
  if (!value) throw new Error(`Missing ${name}`)
  return value
}

it.skipIf(process.env.KK_RELAY_STUDIO_INTEROP !== '1')(
  'streams managed Temp through the opaque Java relay with fixture grants and receipt reporter',
  async () => {
    const [host, portText] = required('KK_RELAY_STUDIO_SOURCE_ADDR').split(':')
    const socket = createConnection({ host, port: Number(portText) })
    let outer: MuxSession | undefined
    let inner: MuxSession | undefined
    try {
      await new Promise<void>((resolve, reject) => {
        socket.once('connect', resolve)
        socket.once('error', reject)
      })
      // Test-only registration metadata lets Java bind this browser key into its Go OPEN fixture.
      socket.write(`${relayPublicKey}\n`)

      outer = new MuxSession({
        send(record) {
          return new Promise<void>((resolve, reject) => {
            socket.write(record, error => error ? reject(error) : resolve())
          })
        },
        close() {
          socket.destroy()
        },
      }, { profile: 'plaintext', initiator: true })
      socket.on('data', bytes => outer?.receive(new Uint8Array(bytes)))
      socket.on('error', () => outer?.close())
      const session = await openRelay(outer, {
        ticket: required('KK_RELAY_STUDIO_TICKET'),
        ticketRef: required('KK_RELAY_STUDIO_TICKET_REF'),
        target: {
          environmentId: required('KK_RELAY_STUDIO_TARGET_ENVIRONMENT_ID'),
          instanceId: required('KK_RELAY_STUDIO_TARGET_INSTANCE_ID'),
          generation: required('KK_RELAY_STUDIO_TARGET_GENERATION'),
          publicKey: required('KK_RELAY_STUDIO_TARGET_PUBLIC_KEY'),
        },
      })
      inner = session
      const operation = '77777777-7777-4777-8777-777777777777'
      const expectedReceipt = '66666666-6666-4666-8666-666666666666'
      const encoder = new TextEncoder()
      const decoder = new TextDecoder()
      const openInvalidUpload = (size: number) => session.openStream('file', encoder.encode(JSON.stringify({
        mode: 'upload', operationId: operation, name: 'invalid.txt', mediaType: 'text/plain', size,
        sha256: '00'.repeat(32),
      })), 2)
      const quota = openInvalidUpload(2 ** 31 + 1)
      expect(JSON.parse(decoder.decode(await quota.accepted))).toEqual({ status: 'QUOTA_EXCEEDED' })
      await quota.closeWrite()
      for await (const chunk of quota) expect(chunk).toHaveLength(0)
      const invalid = openInvalidUpload(3)
      expect(JSON.parse(decoder.decode(await invalid.accepted))).toEqual({ status: 'SEND' })
      await invalid.write(encoder.encode('abc'))
      await invalid.closeWrite()
      const rejected: Buffer[] = []
      for await (const chunk of invalid) rejected.push(Buffer.from(chunk))
      expect(JSON.parse(Buffer.concat(rejected).toString('utf8'))).toEqual({ status: 'DIGEST_MISMATCH' })
      await expect(queryTempUpload(session, operation)).rejects.toMatchObject({ status: 'NOT_PUBLISHED' })

      const payload = encoder.encode('studio-typescript-go-temp\n'.repeat(16_384))
      const file = new File([payload], 'attachment.txt', { type: 'text/plain' })
      const progress: number[] = []
      expect(await uploadTempFile(session, operation, file, sent => progress.push(sent))).toBe(expectedReceipt)
      expect(progress[0]).toBe(0)
      expect(progress.length).toBeGreaterThan(2)
      expect(progress.at(-1)).toBe(payload.length)
      expect(await queryTempUpload(session, operation)).toBe(expectedReceipt)
      expect(await uploadTempFile(session, operation, file, () => {
        throw new Error('replay should not send bytes')
      })).toBe(expectedReceipt)
      const chunks: Buffer[] = []
      await readTempFile(session, chunk => { chunks.push(Buffer.from(chunk)) })
      expect(Buffer.concat(chunks)).toEqual(Buffer.from(payload))
    } finally {
      inner?.close()
      outer?.close()
      socket.destroy()
    }
  },
  30_000,
)
