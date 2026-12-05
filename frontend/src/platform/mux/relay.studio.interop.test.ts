import { createConnection } from 'node:net'
import { expect, it } from 'vitest'
import { openRelay, relayPublicKey } from './relay'
import { MuxSession } from './session'

function required(name: string): string {
  const value = process.env[name]
  if (!value) throw new Error(`Missing ${name}`)
  return value
}

it.skipIf(process.env.KK_RELAY_STUDIO_INTEROP !== '1')(
  'opens a browser FILE relay through Java Studio and echoes from the Go relay responder',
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
      // Node socket Buffers and jsdom's Uint8Array may come from different realms.
      socket.on('data', bytes => outer?.receive(new Uint8Array(bytes)))
      socket.on('error', () => outer?.close())
      inner = await openRelay(outer, {
        ticket: required('KK_RELAY_STUDIO_TICKET'),
        ticketRef: required('KK_RELAY_STUDIO_TICKET_REF'),
        target: {
          environmentId: required('KK_RELAY_STUDIO_TARGET_ENVIRONMENT_ID'),
          instanceId: required('KK_RELAY_STUDIO_TARGET_INSTANCE_ID'),
          generation: required('KK_RELAY_STUDIO_TARGET_GENERATION'),
          publicKey: required('KK_RELAY_STUDIO_TARGET_PUBLIC_KEY'),
        },
      })
      const file = inner.openStream('file', new Uint8Array(), 2)
      await file.accepted
      // Normalize TextEncoder bytes to Mux's realm before its strict Uint8Array validation.
      const payload = new Uint8Array(new TextEncoder().encode('studio-typescript-go-file-probe'))
      await file.write(payload)
      await file.closeWrite()
      const chunks: Buffer[] = []
      for await (const chunk of file) chunks.push(Buffer.from(chunk))
      expect(Buffer.concat(chunks).toString('utf8')).toBe('studio-typescript-go-file-probe')
    } finally {
      inner?.close()
      outer?.close()
      socket.destroy()
    }
  },
  30_000,
)
