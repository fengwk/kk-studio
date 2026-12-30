// Offline integration check: node --test deploy/local/test-wait.mjs (requires the cached Node image).
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import test from 'node:test'

test('local compose up --wait requires a successful App probe, not just a running process', () => {
  const project = `kk-wait-${randomUUID()}`
  const compose = (file, input, ...args) => execFileSync('docker', [
    'compose', '--env-file', '/dev/null', '-p', project, '-f', file, ...args,
  ], { input, encoding: 'utf8', stdio: 'pipe' })
  const config = compose(path.join(import.meta.dirname, 'compose.yaml'), '', 'config', '--format', 'json')
  const { app } = JSON.parse(config).services
  // Only project the effective probe into the fixture. Never start the local stack or mount its data.
  const dockerfile = readFileSync(path.resolve(app.build.context, app.build.dockerfile), 'utf8')
  const imageProbe = /^HEALTHCHECK .*?CMD (.+)$/mu.exec(dockerfile.replaceAll('\\\n', ' '))
  assert.notEqual(app.healthcheck?.disable, true)
  const probe = app.healthcheck?.test ?? ['CMD-SHELL', imageProbe[1]]
  const fixture = JSON.stringify({ services: { app: {
    image: 'node:24.21.0-bookworm-slim', network_mode: 'none',
    command: ['sh', '-ec', `cat > /usr/local/bin/curl <<'EOF'
#!/usr/bin/env node
fetch(process.argv.at(-1)).then(response => {
  if (!response.ok && process.argv.slice(2).some(arg => /^-[a-zA-Z]*f/.test(arg) || arg === '--fail')) {
    console.log(response.status)
    process.exitCode = 1
  }
})
EOF
chmod +x /usr/local/bin/curl
exec node -e 'require("node:http").createServer((req, res) => {
  res.statusCode = req.url !== "/actuator/health" ? 404 : require("node:fs").existsSync("/tmp/ready") ? 200 : 503
  res.end()
}).listen(8080, "127.0.0.1")'`],
    healthcheck: { test: probe, interval: '1s', start_period: '20s', start_interval: '1s' },
  } } })
  const run = (...args) => compose('-', fixture, ...args)
  const up = (seconds) => run('up', '--pull', 'never', '--no-build', '--wait', '--wait-timeout', seconds)
  const state = () => JSON.parse(execFileSync('docker', ['inspect', '--format', '{{json .State}}', run('ps', '-q', 'app').trim()]))
  try {
    const waitSeconds = 4
    const started = performance.now()
    assert.throws(() => up(String(waitSeconds)), (error) => {
      // execFileSync includes --wait-timeout in every error message, even on startup failure.
      assert.equal(error.status, 1)
      assert.match(error.stderr, new RegExp(`^application not healthy after ${waitSeconds}s$`, 'm'))
      assert.ok(performance.now() - started >= waitSeconds * 1000, 'Compose exited before the wait deadline')
      return true
    })
    const pending = state()
    assert.equal(pending.Running, true)
    assert.equal(pending.Health.Status, 'starting')
    assert.ok(pending.Health.Log.some(({ ExitCode, Output }) => ExitCode === 1 && Output.trim() === '503'))
    run('exec', '-T', 'app', 'touch', '/tmp/ready')
    up('10')
    assert.equal(state().Health.Status, 'healthy')
  } finally {
    run('down', '--timeout', '1')
  }
})
