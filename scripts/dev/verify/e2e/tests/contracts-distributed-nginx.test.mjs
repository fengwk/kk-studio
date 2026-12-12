/** Internal NodeMux ingress must carry grant RPC and relay streams. */

import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../../lib/repo-root.mjs'

const ROOT = repositoryRoot()
const NGINX = readFileSync(path.join(ROOT, 'deploy/distributed/nginx.conf.template'), 'utf8')

test('distributed NodeMux ingress forwards /ws/cluster to the matching app node', () => {
  for (const [port, upstream] of [[8444, 'app_a'], [8445, 'app_b']]) {
    const server = [...NGINX.matchAll(/^    server \{([\s\S]*?)^    \}/gm)]
      .map(([, block]) => block)
      .find((block) => block.includes(`listen ${port} ssl;`))
    assert.ok(server, `TLS server on port ${port} must exist`)
    const cluster = server.match(/^        location = \/ws\/cluster \{([\s\S]*?)^        \}/m)?.[1]
    assert.ok(cluster, `port ${port} must accept the NodeMux upgrade`)
    assert.match(cluster, new RegExp(`proxy_pass http://${upstream};`))
    assert.match(server, /location \/ \{ return 404; \}/)
  }
})
