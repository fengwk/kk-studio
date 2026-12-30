#!/usr/bin/env node
/** Issue a real, one-time Environment bind code using the current authenticated Studio session. */

import { readFileSync } from 'node:fs'

import { isStudioSessionCookie } from '../../../../../deploy/reliability/e2e-studio-login.mjs'
import { issueEnvironmentBindCode, requireEnvironmentId } from './daemon-binding.mjs'
import { setStudioCookie } from './http.mjs'

function fail(message) {
  process.stderr.write(`ERROR: ${message}\n`)
  process.exit(1)
}

function args(argv) {
  const parsed = {}
  for (let index = 0; index < argv.length; index += 2) {
    const key = argv[index]
    if (!['--studio', '--environment-id'].includes(key) || argv[index + 1] === undefined || Object.hasOwn(parsed, key)) {
      fail('usage: issue-bind-code.mjs --studio <origin> --environment-id <positive int64>')
    }
    parsed[key] = argv[index + 1]
  }
  let id
  try {
    id = requireEnvironmentId(parsed['--environment-id'])
  } catch (error) {
    fail(error.message)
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
  return { studio: studio.origin, id }
}

async function main() {
  const { studio, id } = args(process.argv.slice(2))
  const cookie = readFileSync(0, 'utf8').trim()
  if (!isStudioSessionCookie(cookie, studio)) {
    fail('a Studio session cookie is required on stdin')
  }
  setStudioCookie(studio, cookie)
  process.stdout.write(`${await issueEnvironmentBindCode(studio, id)}\n`)
}

main().catch((error) => fail(`cannot issue an Environment binding code${error.status ? ` (HTTP ${error.status})` : ''}`))
