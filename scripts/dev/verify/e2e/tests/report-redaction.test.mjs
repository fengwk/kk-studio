import assert from 'node:assert/strict'
import { execFile } from 'node:child_process'
import { copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { promisify } from 'node:util'
import { redactSecrets, writeReportArtifact } from '../lib/redact.mjs'
import { REPO_ROOT } from '../../../lib/repo-root.mjs'

const execute = promisify(execFile)

function temporaryReport(t) {
  const directory = mkdtempSync(path.join(tmpdir(), 'e2e-redaction-'))
  t.after(() => rmSync(directory, { recursive: true, force: true }))
  return directory
}

test('report JSON masks nested strings before encoding and preserves numeric facts and binary bytes', (t) => {
  // 合成值不应进入制品；JSON 内的错误正文必须在引号转义前脱敏。
  const directory = temporaryReport(t)
  const secret = '00000000-0000-4000-8000-000000000001'
  const requestId = '00000000-0000-4000-8000-000000000002'
  const file = path.join(directory, 'diagnostic.json')
  writeReportArtifact(file, JSON.stringify({
    error: `upstream body: ${JSON.stringify({ API_KEY: `prefix\"${secret}`, Authorization: `Bearer ${secret}` })}`,
    nested: [{
      apiKey: secret, Authorization: `Bearer ${secret}`, password: secret, inputTokens: 42, configured: false,
      threadId: '9223372036854775807', requestId, output_tokens: '19', leaseToken: secret,
      headers: {
        'X-Goog-Api-Key': secret, 'content-type': 'application/json',
        'Set-Cookie': [`studio_session=${secret}; HttpOnly`, `other=${secret}; Secure`],
      },
      credential: { value: secret, parts: [secret, { value: secret }], credentialId: '123', configured: true },
    }],
  }))
  const text = readFileSync(file, 'utf8')
  assert.equal(text.includes(secret), false, 'JSON must not expose credential values')
  const value = JSON.parse(text)
  assert.deepEqual(value.nested, [{
    apiKey: '[REDACTED]', Authorization: '[REDACTED]', password: '[REDACTED]', inputTokens: 42, configured: false,
    threadId: '9223372036854775807', requestId, output_tokens: '19', leaseToken: '[REDACTED]',
    headers: { 'X-Goog-Api-Key': '[REDACTED]', 'content-type': 'application/json', 'Set-Cookie': ['[REDACTED]', '[REDACTED]'] },
    credential: { value: '[REDACTED]', parts: ['[REDACTED]', { value: '[REDACTED]' }], credentialId: '123', configured: true },
  }])
  assert.match(value.error, /\[REDACTED\]/)

  const binary = Uint8Array.from([0, 255, 3, 128])
  const binaryFile = path.join(directory, 'screenshot.bin')
  writeReportArtifact(binaryFile, binary)
  assert.deepEqual(readFileSync(binaryFile), Buffer.from(binary))
  const textFile = path.join(directory, 'error.txt')
  writeReportArtifact(textFile, `Authorization: Bearer ${secret}`)
  assert.equal(readFileSync(textFile, 'utf8'), 'Authorization: [REDACTED]')
})

test('mixed error text masks headers, cookie pairs and nested credential values without consuming adjacent facts', () => {
  const placeholder = 'synthetic-value'
  const text = [
    `x-api-key: ${placeholder}`,
    `x-goog-api-key: ${placeholder}`,
    `Authorization: Basic ${placeholder}`,
    `Proxy-Authorization: Digest username="${placeholder}", response="${placeholder}"`,
    `Cookie: studio_session=${placeholder}; other=${placeholder}`,
    `Set-Cookie: __Host-studio_session=${placeholder}; Path=/; Secure`,
    `cookies: studio_session=${placeholder}; __Host-studio_session=${placeholder}`,
    `upstream: {"credential":\n{"value":"${placeholder}","parts":["${placeholder}",{"value":"${placeholder}"}],"configured":true},"threadId":"128","inputTokens":42}`,
  ].join('\r\n')
  const result = redactSecrets(text)
  assert.equal(result.includes(placeholder), false, 'mixed text: a header, cookie or nested credential escaped redaction')
  assert.deepEqual(result.split('\r\n').slice(0, 7), [
    'x-api-key: [REDACTED]', 'x-goog-api-key: [REDACTED]', 'Authorization: [REDACTED]', 'Proxy-Authorization: [REDACTED]',
    'Cookie: [REDACTED]', 'Set-Cookie: [REDACTED]', 'cookies: studio_session: [REDACTED]; __Host-studio_session: [REDACTED]',
  ])
  assert.deepEqual(JSON.parse(result.split('upstream: ')[1]), {
    credential: { value: '[REDACTED]', parts: ['[REDACTED]', { value: '[REDACTED]' }], configured: true },
    threadId: '128', inputTokens: 42,
  })
  assert.equal(redactSecrets(result), result, 'writing an already redacted error must preserve its contents')
  const truncated = redactSecrets(`HTTP 500: {"credential":{"value":"${placeholder}`)
  assert.equal(truncated.includes(placeholder), false, 'truncated HTTP error: credential.value escaped redaction')
})

test('the real API runner redacts failures in cases, summary, markdown, error artifacts and stderr', async (t) => {
  // 真实 CLI 对隔离 HTTP 夹具发请求，验证实际报告链，不替换用例或写盘入口。
  const directory = temporaryReport(t)
  const secrets = ['fixture-basic', 'fixture-provider-key', 'fixture-cookie', 'fixture-nested', crypto.randomUUID()]
  // 仅提供执行所需的静态源码夹具；CLI 不能看到真实工作区的 runtime 日志或环境变量。
  const isolatedRoot = path.join(directory, 'repo')
  const catalogs = 'server/platform/runtime/src/test/resources/fun/fengwk/kkstudio/platform/harness/persistence/postgresql'
  for (const relative of ['client/web/package.json', `${catalogs}/pi-model-catalog.json`, `${catalogs}/e2e-model-variants.json`]) {
    const target = path.join(isolatedRoot, relative)
    mkdirSync(path.dirname(target), { recursive: true })
    copyFileSync(path.join(REPO_ROOT, relative), target)
  }
  const requests = []
  const server = createServer((request, response) => {
    requests.push(request.url)
    if (request.url === '/api/auth/login') {
      response.writeHead(200, {
        'Content-Type': 'application/json',
        'Set-Cookie': 'studio_session=fixture; HttpOnly',
      })
      response.end('{}')
      return
    }
    if (request.url === '/api/auth/me') {
      response.setHeader('Content-Type', 'application/json')
      response.end(JSON.stringify({ id: '9007199254740993', role: 'ADMIN' }))
      return
    }
    if (request.url === '/api/platform/providers') {
      response.setHeader('Content-Type', 'application/json')
      response.end(JSON.stringify([{ name: 'unconfigured', credential: { configured: false }, baseUrl: null }]))
      return
    }
    response.writeHead(500, { 'Content-Type': 'text/plain' })
    response.end([
      `Authorization: Basic ${secrets[0]}`,
      `Cookie: studio_session=${secrets[2]}`,
      `GET /api/harness/files?fileToken=${secrets[4]}`,
      JSON.stringify({ headers: { 'x-api-key': secrets[1] }, credential: { value: secrets[3] }, environmentId: '128' }),
    ].join('\n'))
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  t.after(() => new Promise((resolve) => server.close(resolve)))
  const { port } = server.address()
  const outcome = await execute(process.execPath, [
    path.join(REPO_ROOT, 'scripts/dev/verify/e2e/run-matrix.mjs'),
    '--base-url', `http://127.0.0.1:${port}`,
    '--only', 'seed.structured_model_config',
    '--report-root', directory,
  ], { timeout: 15000, cwd: isolatedRoot, env: { KK_STUDIO_REPO_ROOT: isolatedRoot } }).then(
    (result) => ({ ...result, code: 0 }),
    (error) => error,
  )
  assert.equal(outcome.code, 1, 'the failed HTTP case must remain a failure')
  assert.deepEqual(requests, ['/api/auth/login', '/api/platform/providers', '/api/auth/me', '/api/platform/models'])
  const latest = path.join(directory, 'latest')
  for (const relative of [
    'cases/seed.structured_model_config.json',
    'summary.json',
    'report.md',
    'artifacts/seed_structured_model_config/error.txt',
  ]) {
    const contents = readFileSync(path.join(latest, relative), 'utf8')
    for (const secret of secrets) {
      assert.equal(contents.includes(secret), false, `${relative} exposed a credential`)
    }
    assert.match(contents, /\[REDACTED\]/)
    if (relative.endsWith('.json')) JSON.parse(contents)
  }
  for (const secret of secrets) {
    assert.equal(outcome.stderr.includes(secret), false, 'stderr exposed a credential')
  }
  assert.equal(JSON.parse(readFileSync(path.join(latest, 'summary.json'), 'utf8')).totals.fail, 1)
})
