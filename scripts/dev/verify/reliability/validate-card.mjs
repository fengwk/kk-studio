#!/usr/bin/env node
/** Validate an owner-provisioned native kk-cli card store before mounting it into Compose. */

import { lstatSync, readFileSync, readdirSync, realpathSync } from 'node:fs'
import path from 'node:path'

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/

function fail(message) {
  process.stderr.write(`ERROR: ${message}\n`)
  process.exit(1)
}

function privatePath(file, mode, directory) {
  let stat
  try {
    stat = lstatSync(file)
  } catch {
    fail('the native card store or card files are missing')
  }
  if (stat.isSymbolicLink() || (directory ? !stat.isDirectory() : !stat.isFile())) {
    fail('native card paths must be real directories and regular files')
  }
  if (stat.uid !== process.getuid() || (stat.mode & 0o777) !== mode) {
    fail('native card paths must be owner-owned with private permissions')
  }
}

const [root, id, expectedName] = process.argv.slice(2)
if (!root || !path.isAbsolute(root) || !UUID.test(id ?? '')) {
  fail('usage: validate-card.mjs <absolute-card-root> <environment-uuid> [environment-name]')
}
let canonicalRoot
try {
  canonicalRoot = realpathSync(root)
} catch {
  fail('the native card root does not exist')
}
if (canonicalRoot !== root) {
  fail('the native card root must be a canonical absolute path')
}
privatePath(root, 0o700, true)
let entries
try {
  entries = readdirSync(root)
} catch {
  fail('the native card root cannot be read')
}
if (entries.length !== 1 || entries[0] !== id) {
  fail('each mounted card root must contain only the requested Environment card')
}
const card = path.join(root, id)
privatePath(card, 0o700, true)
privatePath(path.join(card, 'daemon.json'), 0o600, false)
privatePath(path.join(card, 'daemon.token'), 0o600, false)

let metadata
try {
  metadata = JSON.parse(readFileSync(path.join(card, 'daemon.json'), 'utf8'))
} catch {
  fail('native card metadata is invalid')
}
if (
  metadata.environmentId !== id
  || typeof metadata.environmentName !== 'string'
  || (expectedName !== undefined && metadata.environmentName !== expectedName)
  || typeof metadata.studioOrigin !== 'string'
) {
  fail('native card identity does not match the requested Environment')
}
let origin
try {
  origin = new URL(metadata.studioOrigin)
} catch {
  fail('native card Studio origin is invalid')
}
if (origin.protocol !== 'https:' || origin.origin !== metadata.studioOrigin) {
  fail('container reliability requires a trusted HTTPS Studio origin in the native card')
}
const publicKey = metadata.studioPublicKey
if (typeof publicKey !== 'string') {
  fail('native card Studio trust key is missing')
}
const decoded = Buffer.from(publicKey, 'base64')
if (decoded.length !== 32 || decoded.toString('base64') !== publicKey) {
  fail('native card Studio trust key is invalid')
}
