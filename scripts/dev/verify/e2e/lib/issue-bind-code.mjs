#!/usr/bin/env node
/** Issue a real, one-time Environment bind code using the current authenticated Studio session. */

import { readFileSync } from 'node:fs'

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/

function fail(message) {
  process.stderr.write(`ERROR: ${message}\n`)
  process.exit(1)
}

function args(argv) {
  const parsed = {}
  for (let index = 0; index < argv.length; index += 2) {
    const key = argv[index]
    if (!['--studio', '--env'].includes(key) || argv[index + 1] === undefined || parsed[key]) {
      fail('usage: issue-bind-code.mjs --studio <origin> --env <uuid>')
    }
    parsed[key] = argv[index + 1]
  }
  if (!parsed['--studio'] || !UUID.test(parsed['--env'] ?? '')) {
    fail('a Studio origin and canonical Environment UUID are required')
  }
  let studio
  try {
    studio = new URL(parsed['--studio'])
  } catch {
    fail('invalid Studio origin')
  }
  if (!['http:', 'https:'].includes(studio.protocol) || studio.origin !== parsed['--studio']) {
    fail('Studio URL must be an HTTP(S) origin')
  }
  return { studio: studio.origin, id: parsed['--env'] }
}

async function main() {
  const { studio, id } = args(process.argv.slice(2))
  const cookie = readFileSync(0, 'utf8').trim()
  if (!/^studio_session=[^;\s]+$/.test(cookie)) {
    fail('a Studio session cookie is required on stdin')
  }
  const headers = { Cookie: cookie, Origin: studio }
  const detail = await fetch(`${studio}/api/platform/environments/${id}`, { headers, redirect: 'manual' })
  if (!detail.ok) {
    fail(`Environment lookup failed (HTTP ${detail.status})`)
  }
  const environment = await detail.json()
  if (environment.id !== id || typeof environment.version !== 'string') {
    fail('Studio returned an invalid Environment version')
  }
  const issued = await fetch(`${studio}/api/platform/environments/${id}/bind-codes`, {
    method: 'POST',
    headers: { ...headers, 'Content-Type': 'application/json' },
    body: JSON.stringify({ expectedVersion: environment.version }),
    redirect: 'manual',
  })
  if (!issued.ok) {
    fail(`Binding code issuance failed (HTTP ${issued.status})`)
  }
  const response = await issued.json()
  if (typeof response.code !== 'string' || response.code.length === 0 || /[\r\n]/.test(response.code)) {
    fail('Studio returned an invalid binding code')
  }
  process.stdout.write(`${response.code}\n`)
}

main().catch(() => fail('cannot issue an Environment binding code'))
