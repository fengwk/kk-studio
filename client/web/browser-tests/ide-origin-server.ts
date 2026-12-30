import { createServer, type Server } from 'node:http'
import { resolveBrowserPort } from '../browser-test-config'

export interface IdeResponse {
  status?: number
  contentType?: string
  body: string
}

export interface IdeTestServer {
  origin: string
  studioOrigin: string
  close: () => Promise<void>
}

/** Serve the mock workbench from a distinct port with the exact credentialed Studio CORS policy. */
export async function startIdeTestServer(
  handle: (url: URL, method: string) => IdeResponse | Promise<IdeResponse>,
  studioOrigin = `http://127.0.0.1:${resolveBrowserPort()}`,
): Promise<IdeTestServer> {
  const server: Server = createServer((request, response) => {
    response.setHeader('Access-Control-Allow-Origin', studioOrigin)
    response.setHeader('Access-Control-Allow-Credentials', 'true')
    response.setHeader('Vary', 'Origin')
    if (request.method === 'OPTIONS') {
      response.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS')
      response.writeHead(204).end()
      return
    }
    void Promise.resolve()
      .then(() => handle(new URL(request.url ?? '/', 'http://127.0.0.1'), request.method ?? 'GET'))
      .then(result => {
        response.writeHead(result.status ?? 200, { 'Content-Type': result.contentType ?? 'text/plain; charset=utf-8' })
        response.end(result.body)
      })
      .catch(() => {
        response.writeHead(500).end()
      })
  })

  await new Promise<void>((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', () => {
      server.off('error', reject)
      resolve()
    })
  })
  const address = server.address()
  if (address == null || typeof address === 'string') {
    await new Promise<void>(resolve => server.close(() => resolve()))
    throw new Error('IDE test server did not bind a TCP port')
  }

  return {
    origin: `http://127.0.0.1:${address.port}`,
    studioOrigin,
    close: () => new Promise<void>((resolve, reject) => {
      server.close(error => error == null ? resolve() : reject(error))
    }),
  }
}
