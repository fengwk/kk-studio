/** Every Compose stack runs one pinned MinIO image and shares one bucket bootstrap script. */

import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { createHash, createHmac } from 'node:crypto'
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../../lib/repo-root.mjs'

const ROOT = repositoryRoot()
const SCRIPT = path.join(ROOT, 'deploy/dependencies/minio/init-bucket.sh')
const IMAGE = 'fengwk/minio@sha256:ea0a48a13c701cf2c4397b3a9c0fe9e10ed65b2f58f056bf07e2ce7308123535'
// The region every bootstrap service passes, which is the one its Studio signs with.
const STACKS = {
  'deploy/local/compose.yaml': '${KK_STUDIO_S3_REGION:-us-east-1}',
  'deploy/test/compose.yaml': 'us-east-1',
  'deploy/distributed/compose.yaml': 'us-east-1',
  'scripts/dev/verify/e2e/stack.compose.yaml': '${KK_STUDIO_STORAGE_S3_REGION:-us-east-1}',
}
const USER = 'init-user'
const PASSWORD = 'init-password-value'

test('all stacks share the pinned MinIO image and mount the shared bootstrap script', () => {
  for (const stack of Object.keys(STACKS)) {
    const compose = readFileSync(path.join(ROOT, stack), 'utf8')
    // The key line may carry a YAML anchor.
    const service = (name) => compose.match(new RegExp(`^  ${name}:(?: &\\S+)?\\n([\\s\\S]*?)(?=^  \\S|^\\S|(?![\\s\\S]))`, 'm'))?.[1]
    for (const name of ['minio', 'minio-init']) {
      assert.deepEqual([...service(name).matchAll(/^\s+image: (.+)$/gm)].map((m) => m[1]), [IMAGE], `${stack} ${name}`)
      assert.match(service(name), /^    platform: linux\/amd64$/m, `${stack} ${name}`)
    }
    const mount = service('minio-init').match(/^      - (\S+):\/init-bucket\.sh:ro$/m)
    assert.equal(path.resolve(ROOT, path.dirname(stack), mount[1]), SCRIPT, stack)
  }
  assert.ok(readFileSync(path.join(ROOT, 'deploy/dependencies/minio/README.md'), 'utf8').includes(IMAGE))
})

test('every bootstrap service signs for the region its Studio uses', () => {
  for (const [stack, region] of Object.entries(STACKS)) {
    const compose = readFileSync(path.join(ROOT, stack), 'utf8')
    const buckets = [...compose.matchAll(/^\s+MINIO_BUCKET: .*\n(.*)$/gm)]
    assert.ok(buckets.length > 0, stack)
    for (const [, next] of buckets) {
      assert.equal(next.trim(), `KK_STUDIO_STORAGE_S3_REGION: ${region}`, stack)
    }
  }
})

const hmac = (key, value) => createHmac('sha256', key).update(value).digest()
const sha256 = (value) => createHash('sha256').update(value).digest('hex')

/** Check an AWS Signature Version 4 request the way S3 does, for one account and region. */
function signedBy(request, { user, password, region }) {
  const match = /^AWS4-HMAC-SHA256 Credential=(.*)\/(\d{8})\/([^/]+)\/s3\/aws4_request, SignedHeaders=([^,]+), Signature=([0-9a-f]{64})$/
    .exec(request.headers.authorization ?? '')
  // Some curl releases percent-encode the access key in the credential scope.
  if (!match || decodeURIComponent(match[1]) !== user || match[3] !== region) return false
  const [, , date, , signedHeaders, signature] = match
  const canonical = [
    request.method,
    request.url,
    '',
    ...signedHeaders.split(';').map((name) => `${name}:${request.headers[name].trim()}`),
    '',
    signedHeaders,
    request.headers['x-amz-content-sha256'] ?? sha256(''),
  ].join('\n')
  const scope = `${date}/${region}/s3/aws4_request`
  const toSign = ['AWS4-HMAC-SHA256', request.headers['x-amz-date'], scope, sha256(canonical)].join('\n')
  const key = [date, region, 's3', 'aws4_request'].reduce(hmac, `AWS4${password}`)
  return hmac(key, toSign).toString('hex') === signature
}

/**
 * Run the script with the real curl, connected to a fake S3 server. The server rejects requests
 * that are not signed by the expected account, then answers with the given status and error code.
 * A silent server never answers. A wrapper records curl's arguments and shortens the total
 * timeout, so a script without one hangs.
 */
async function runScript({ status = 200, code, silent = false, user = USER, password = PASSWORD, region, unset } = {}) {
  const directory = mkdtempSync(path.join(tmpdir(), 'kk-studio-minio-init-'))
  const requests = []
  const server = createServer((request, response) => {
    requests.push(`${request.method} ${request.url}`)
    if (silent) return
    const signed = signedBy(request, { user, password, region: region ?? 'us-east-1' })
    const error = signed ? code : 'SignatureDoesNotMatch'
    response.writeHead(signed ? status : 403, { 'content-type': 'application/xml' })
    response.end(error ? `<?xml version="1.0" encoding="UTF-8"?>\n<Error><Code>${error}</Code><Message>detail</Message></Error>` : '')
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  try {
    const log = path.join(directory, 'argv')
    const curl = execFileSync('/bin/sh', ['-c', 'command -v curl'], { encoding: 'utf8' }).trim()
    writeFileSync(
      path.join(directory, 'curl'),
      `#!/bin/sh
printf '%s\\n' "$@" > '${log}'
count=$#
previous=
for argument; do
  if [ "$previous" = --max-time ]; then set -- "$@" 1; else set -- "$@" "$argument"; fi
  previous=$argument
done
shift "$count"
exec '${curl}' --connect-to minio:9000:127.0.0.1:${server.address().port} "$@"
`,
      { mode: 0o755 },
    )
    const env = {
      PATH: `${directory}:${process.env.PATH}`,
      MINIO_ROOT_USER: user,
      MINIO_ROOT_PASSWORD: password,
      MINIO_BUCKET: 'init-bucket',
      ...(region && { KK_STUDIO_STORAGE_S3_REGION: region }),
    }
    delete env[unset]
    const child = spawn('/bin/sh', [SCRIPT], { env, detached: true })
    let output = ''
    for (const stream of [child.stdout, child.stderr]) stream.on('data', (chunk) => { output += chunk })
    const hung = setTimeout(() => process.kill(-child.pid, 'SIGKILL'), 10_000)
    const exit = await new Promise((resolve) => child.on('close', resolve))
    clearTimeout(hung)
    return { status: exit, output, requests, argv: existsSync(log) ? readFileSync(log, 'utf8') : null }
  } finally {
    server.closeAllConnections()
    server.close()
    rmSync(directory, { recursive: true, force: true })
  }
}

test('a new bucket or one this account already owns succeeds', async () => {
  for (const [options, output] of [
    [{ status: 200 }, 'created bucket init-bucket\n'],
    [{ status: 409, code: 'BucketAlreadyOwnedByYou' }, 'bucket init-bucket already exists\n'],
  ]) {
    const run = await runScript(options)
    assert.deepEqual([run.status, run.output], [0, output])
    assert.deepEqual(run.requests, ['PUT /init-bucket'])
  }
})

test('any other answer fails with the HTTP status and the server error code', async () => {
  for (const [status, code] of [
    [409, 'BucketAlreadyExists'],
    [409, 'OperationAborted'],
    [403, 'AccessDenied'],
    [503, 'SlowDown'],
  ]) {
    const run = await runScript({ status, code })
    assert.deepEqual([run.status, run.output], [1, `cannot create bucket init-bucket: HTTP ${status} ${code}\n`])
  }
})

test('quotes and backslashes in credentials are signed literally', async () => {
  const user = 'in"it\\user'
  const password = 'pa"ss\\word\\t\\'
  const run = await runScript({ user, password })
  assert.deepEqual([run.status, run.output], [0, 'created bucket init-bucket\n'])
  assert.ok(!run.argv.includes('pa"ss') && !run.argv.includes('in"it'))
})

test('credentials with control characters are rejected before curl runs', async () => {
  for (const options of [{ user: 'init\nuser' }, { password: 'secret\nvalue' }, { password: 'secret\rvalue' }, { password: 'secret\tvalue' }]) {
    const run = await runScript(options)
    assert.deepEqual(
      [run.status, run.output, run.argv],
      [1, 'MINIO_ROOT_USER and MINIO_ROOT_PASSWORD must not contain control characters\n', null],
    )
  }
})

test('the request is signed for the configured region', async () => {
  const run = await runScript({ region: 'eu-west-1' })
  assert.deepEqual([run.status, run.output], [0, 'created bucket init-bucket\n'])
})

test('a server that never answers fails after the total timeout', async () => {
  const run = await runScript({ silent: true })
  // 28 is curl's operation timeout.
  assert.equal(run.status, 28, run.output)
  assert.match(run.argv, /^--connect-timeout\n5\n--max-time\n30$/m)
  assert.ok(!run.output.includes(PASSWORD))
})

test('credentials stay out of the curl arguments and the output', async () => {
  const run = await runScript({ status: 403, code: 'AccessDenied' })
  assert.ok(!run.argv.includes(PASSWORD) && !run.output.includes(PASSWORD))
})

test('a missing variable aborts before curl runs', async () => {
  for (const name of ['MINIO_ROOT_USER', 'MINIO_ROOT_PASSWORD', 'MINIO_BUCKET']) {
    const run = await runScript({ unset: name })
    assert.notEqual(run.status, 0, name)
    assert.ok(run.output.includes(name), name)
    assert.equal(run.argv, null, name)
  }
})
