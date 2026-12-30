/** Generic scripts/dev/app.sh behavior that the shared preview still depends on. */

import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { once } from 'node:events'
import { createServer } from 'node:http'
import { chmodSync, copyFileSync, existsSync, mkdirSync, readFileSync, rmSync, unlinkSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import test from 'node:test'

import { REPOSITORY_ROOT, functionBody, readText, runBash } from './support/shell.mjs'
import { DEV_SCRIPT, cleanPreviewEnvironment, sourceDevScript, withTempDir } from './support/shared-preview.mjs'

const output = (result) => result.stdout + result.stderr

function executable(file, content) {
  writeFileSync(file, content)
  chmodSync(file, 0o755)
}

test('test intent: artifact_current binds a built artifact to its revision', () => {
  // `DEV_SKIP_PACKAGE=true` is the only thing standing between a restart and a JAR from a previous
  // revision. Each case asserts the boolean decision of the real function.
  withTempDir((root) => {
    const artifact = path.join(root, 'kk-studio-web-1.0.0.jar')
    const stamp = path.join(root, '.kk-studio-revision')
    const revision = '9c73718d94be910308e6b075dd70ab7075b2ae46'
    const artifactCurrent = (expected) =>
      sourceDevScript(`artifact_current '${artifact}' '${stamp}' '${expected}'`, {
        DEV_WORK_DIR: path.join(root, 'runtime'),
      })

    assert.notEqual(artifactCurrent(revision).status, 0, 'missing artifact')
    // A source-snapshot workspace has no revision to compare and keeps its artifact.
    writeFileSync(artifact, 'jar\n')
    assert.equal(artifactCurrent('').status, 0, 'snapshot workspace')
    assert.notEqual(artifactCurrent(revision).status, 0, 'missing stamp')
    writeFileSync(stamp, 'deadbeef\n')
    assert.notEqual(artifactCurrent(revision).status, 0, 'mismatched stamp')
    for (const recorded of [`${revision}\n`, `\n${revision}\n`, revision]) {
      writeFileSync(stamp, recorded)
      const result = artifactCurrent(revision)
      assert.equal(result.status, 0, `stamp ${JSON.stringify(recorded)} must match release ${revision}: ${result.stderr}`)
    }
  })
})

test('test intent: the backend is rebuilt when the stamp is stale', () => {
  // The stamp written at the previous build decides whether Maven may be skipped; shell wiring must
  // call the same predicate, otherwise the helper could be correct while the lifecycle still serves
  // stale artifacts.
  const packageBody = functionBody(DEV_SCRIPT, 'package_backend')
  assert.ok(
    packageBody.includes('artifact_current "$BACKEND_JAR" "$BACKEND_JAR_REVISION_STAMP" "$(current_revision)"'),
  )
  assert.ok(packageBody.includes('mvn -f "$REPO_ROOT/server/pom.xml" -pl web -am -DskipTests clean package'))
  assert.ok(packageBody.includes("printf '%s\\n' \"$(current_revision)\" > \"$BACKEND_JAR_REVISION_STAMP\""))
  // `mvn clean` removes the JAR and the stamp together, so the stamp can never claim that a deleted
  // artifact is current.
  assert.ok(readText(DEV_SCRIPT).includes('BACKEND_JAR_REVISION_STAMP="$REPO_ROOT/server/web/target/.kk-studio-revision"'))
  const revisionFn = functionBody(DEV_SCRIPT, 'current_revision')
  assert.ok(revisionFn.includes('git -C "$REPO_ROOT" rev-parse HEAD'))
  assert.ok(revisionFn.includes('|| true'))
})

function withAppFixture(run) {
  withTempDir((root) => {
    const appHome = path.join(root, 'app')
    mkdirSync(path.join(appHome, 'scripts/dev'), { recursive: true })
    // 仓库根由 worktree 标记向上解析，因此夹具必须是一个可识别的 checkout。
    mkdirSync(path.join(appHome, '.git'))
    // 入口在 source 期就从根 POM 版本推导 JAR 路径。
    mkdirSync(path.join(appHome, 'server'), { recursive: true })
    writeFileSync(
      path.join(appHome, 'server/pom.xml'),
      '<project>\n  <artifactId>kk-studio-parent</artifactId>\n  <version>1.0.0</version>\n</project>\n',
    )
    copyFileSync(DEV_SCRIPT, path.join(appHome, 'scripts/dev/app.sh'))
    mkdirSync(path.join(appHome, 'scripts/dev/lib'))
    for (const name of ['repo-root.sh', 'http-wait.sh', 'toolchain.sh', 'backend-jar.sh', 'port-cleanup.sh', 'e2e-credentials.sh']) {
      copyFileSync(path.join(path.dirname(DEV_SCRIPT), 'lib', name), path.join(appHome, 'scripts/dev/lib', name))
    }
    run(root, appHome)
  })
}

test('test intent: dirty sources at the stamped HEAD rebuild unless explicitly skipped', () => {
  withAppFixture((root, appHome) => {
    const env = { PATH: process.env.PATH, HOME: root, TMPDIR: root, GIT_CONFIG_NOSYSTEM: '1' }
    const setup = runBash(`set -e
      git init -q
      git add server/pom.xml
      git -c user.name=Fixture -c user.email=fixture@example.invalid commit -qm fixture
      echo '<!-- dirty -->' >> server/pom.xml
      git diff --name-only
      git rev-parse HEAD`, { cwd: appHome, env })
    assert.equal(setup.status, 0, output(setup))
    const [dirty, revision] = setup.stdout.trim().split('\n')
    assert.equal(dirty, 'server/pom.xml')
    const target = path.join(appHome, 'server/web/target')
    mkdirSync(target, { recursive: true })
    const stamp = path.join(target, '.kk-studio-revision')
    writeFileSync(stamp, `${revision}\n`)
    writeFileSync(path.join(target, 'kk-studio-web-1.0.0.jar'), 'jar')
    executable(path.join(root, 'mvn'), '#!/bin/sh\necho "$@" >> calls\n')
    const run = (overrides) => {
      const result = runBash('source scripts/dev/app.sh\npackage_backend /synthetic/jdk', {
        cwd: appHome, env: { ...env, PATH: `${root}:${process.env.PATH}`, ...overrides },
      })
      assert.equal(result.status, 0, output(result))
    }
    run({ DEV_SKIP_PACKAGE: 'true' })
    assert.equal(existsSync(path.join(appHome, 'calls')), false)
    run()
    assert.equal(readText(path.join(appHome, 'calls')), `-f ${appHome}/server/pom.xml -pl web -am -DskipTests clean package\n`)
    assert.equal(readText(stamp), `${revision}\n`)
  })
})

test('test intent: frontend dependencies are reinstalled only when the lock changed', () => {
  withAppFixture((root, appHome) => {
    const frontend = path.join(appHome, 'client/web')
    mkdirSync(frontend, { recursive: true })
    const lock = path.join(frontend, 'package-lock.json')
    writeFileSync(lock, '{"lockfileVersion": 3}\n')
    const nodeModules = path.join(frontend, 'node_modules')
    const stamp = path.join(nodeModules, '.kk-studio-package-lock.sha')
    const binDir = path.join(root, 'bin')
    mkdirSync(binDir)
    const npmLog = path.join(root, 'npm.log')
    executable(
      path.join(binDir, 'npm'),
      '#!/usr/bin/env bash\n' +
        'printf \'%s\\n\' "$*" >> "$NPM_LOG"\n' +
        // A real install also (re)creates the tree the stamp lives in.
        'mkdir -p node_modules\n',
    )

    const runEnsure = (overrides = {}) => {
      const environment = cleanPreviewEnvironment()
      delete environment.DEV_SKIP_NPM_INSTALL
      return runBash('source scripts/dev/app.sh\nensure_frontend_deps', {
        cwd: appHome,
        env: {
          ...environment,
          PATH: `${binDir}${path.delimiter}${process.env.PATH}`,
          NPM_LOG: npmLog,
          DEV_WORK_DIR: path.join(root, 'runtime'),
          ...overrides,
        },
      })
    }
    const calls = () => {
      const recorded = existsSync(npmLog) ? readFileSync(npmLog, 'utf8').split('\n').filter(Boolean) : []
      rmSync(npmLog, { force: true })
      return recorded
    }
    const lockDigest = () =>
      spawnSync('git', ['hash-object', 'package-lock.json'], { cwd: frontend, encoding: 'utf8' }).stdout.trim()

    // A missing tree is a plain install, and the fresh tree is stamped.
    let result = runEnsure()
    assert.equal(result.status, 0, result.stderr)
    assert.deepEqual(calls(), ['install'])
    assert.ok(existsSync(nodeModules))
    const firstDigest = readFileSync(stamp, 'utf8').trim()
    assert.match(firstDigest, /^[0-9a-f]{40}$/)
    assert.equal(lockDigest(), firstDigest, 'the stamp must be the lock content hash that a later start recomputes')

    // An unchanged lock reuses the installed tree without invoking npm at all.
    result = runEnsure()
    assert.equal(result.status, 0, result.stderr)
    assert.deepEqual(calls(), [])
    assert.equal(readFileSync(stamp, 'utf8').trim(), firstDigest)

    // A changed lock must force `npm ci` and refresh the stamp.
    writeFileSync(lock, '{"lockfileVersion": 3, "changed": 1}\n')
    result = runEnsure()
    assert.equal(result.status, 0, result.stderr)
    assert.deepEqual(calls(), ['ci'])
    assert.notEqual(readFileSync(stamp, 'utf8').trim(), firstDigest)

    // The explicit skip switch stays a total opt-out: with a changed lock and even with no tree at
    // all, the lifecycle must not invoke npm.
    writeFileSync(lock, '{"lockfileVersion": 3, "changed": 2}\n')
    result = runEnsure({ DEV_SKIP_NPM_INSTALL: 'true' })
    assert.equal(result.status, 0, result.stderr)
    assert.deepEqual(calls(), [])
    rmSync(nodeModules, { recursive: true })
    result = runEnsure({ DEV_SKIP_NPM_INSTALL: 'true' })
    assert.equal(result.status, 0, result.stderr)
    assert.deepEqual(calls(), [])
    assert.ok(!existsSync(nodeModules), 'an explicit skip must not install anything, not even for a missing tree')
    // `npm` is what recreates the skipped tree, so the stamp it owned is gone too; the failed-install
    // case below starts from an explicit, known stamp value.
    mkdirSync(nodeModules)
    const previousDigest = '0'.repeat(40)
    writeFileSync(stamp, `${previousDigest}\n`)

    // A failed install must not leave a fresh-looking stamp, otherwise the next start would reuse a
    // tree that npm never finished rebuilding.
    const failingBin = path.join(root, 'failing-bin')
    mkdirSync(failingBin)
    executable(path.join(failingBin, 'npm'), '#!/usr/bin/env bash\nexit 1\n')
    writeFileSync(lock, '{"lockfileVersion": 3, "changed": 3}\n')
    result = runEnsure({ PATH: [failingBin, binDir, process.env.PATH].join(path.delimiter) })
    assert.notEqual(result.status, 0, 'a failed npm must fail the start')
    assert.equal(readFileSync(stamp, 'utf8').trim(), previousDigest, 'the stamp must only be refreshed after npm succeeded')

    // Without a lock file there is nothing to compare, so the tree is reused.
    unlinkSync(lock)
    rmSync(nodeModules, { recursive: true })
    mkdirSync(nodeModules)
    result = runEnsure()
    assert.equal(result.status, 0, result.stderr)
    assert.deepEqual(calls(), [])
    assert.ok(!existsSync(stamp), 'no lock file means no stamp to maintain')
    const digest = runBash('source scripts/dev/app.sh\nfrontend_package_lock_digest', {
      cwd: appHome,
      env: { ...cleanPreviewEnvironment(), DEV_WORK_DIR: path.join(root, 'runtime') },
    })
    assert.notEqual(digest.status, 0, 'a missing lock file must be reported by status, not by a fabricated digest')
  })
})

test('test intent: readiness fails fast for an exited child and start cleans up', () => {
  // A configuration or startup failure must not consume the whole readiness timeout or leave the
  // other managed process running.
  withTempDir((temporary) => {
    const pidFile = path.join(temporary, 'backend.pid')
    writeFileSync(pidFile, '999999999\n')
    const result = sourceDevScript(`wait_http http://127.0.0.1:1 backend '${pidFile}'`, {
      DEV_READY_TIMEOUT_SECONDS: '30',
    })
    assert.notEqual(result.status, 0)
    assert.ok(result.stderr.includes('backend exited before becoming ready'), output(result))
  })

  const start = functionBody(DEV_SCRIPT, 'start_all')
  assert.match(start, /if ! wait_http\s+"\$BACKEND_URL\/actuator\/health"\s+backend\s+"\$BACKEND_PID_FILE"; then/, 'startup must probe health without a browser session')
  assert.ok(start.includes('if ! wait_http "$FRONTEND_URL/threads" frontend "$FRONTEND_PID_FILE"; then'))
  assert.equal(
    (start.match(/print_logs all >&2\s+stop_all\s+return 1/g) ?? []).length,
    2,
    'both Backend and Frontend readiness failures must log and clean up',
  )
})

test('test intent: credential sync failure stops Backend and preserves its exit status before Vite starts', () => {
  // Run the real startup flow with only the process boundary and readiness checks replaced.
  withTempDir((temporary) => {
    const workDir = path.join(temporary, 'runtime')
    const childPidFile = path.join(temporary, 'backend-child.pid')
    const frontendStarts = path.join(temporary, 'frontend-starts')
    const result = sourceDevScript(
      `require_cmd() { :; }\n` +
        `resolve_build_jdk() { printf '/synthetic/jdk\\n'; }\n` +
        `assert_port_free() { :; }\n` +
        `package_backend() { :; }\n` +
        `ensure_frontend_deps() { :; }\n` +
        `run_backend_detached() { sleep 30 >/dev/null 2>&1 & DETACHED_PID=$!; printf '%s\\n' "$DETACHED_PID" > "$BACKEND_CHILD_PID_FILE"; }\n` +
        `wait_http() { :; }\n` +
        `sync_e2e_provider_credentials() { return 42; }\n` +
        `run_detached() { printf 'started\\n' >> "$FRONTEND_STARTS"; return 0; }\n` +
        `start_all`,
      {
        DEV_WORK_DIR: workDir,
        DEV_KILL_PORTS: 'false',
        BACKEND_CHILD_PID_FILE: childPidFile,
        FRONTEND_STARTS: frontendStarts,
      },
    )

    assert.equal(result.status, 42, output(result))
    assert.match(result.stderr, /==== backend\.log ====/)
    assert.ok(!existsSync(path.join(workDir, 'backend.pid')), 'the managed backend PID file must be removed')
    assert.ok(!existsSync(frontendStarts), 'Vite must not be started after credential sync fails')
    const backendPid = Number(readFileSync(childPidFile, 'utf8').trim())
    assert.throws(() => process.kill(backendPid, 0), { code: 'ESRCH' }, 'the started Backend must be stopped')
  })
})

for (const { seconds, pid = '', expected, limitMs, delayMs = 3500, legacy = false } of [
  { seconds: 2, expected: 1, limitMs: 2750 },
  { seconds: 5, pid: '999999999', expected: 2, limitMs: 1750 },
  { seconds: 1, expected: 1, limitMs: 1400, delayMs: 650, legacy: true },
]) {
  test(`shared HTTP readiness bounds delayed responses (${seconds}s budget, status ${expected})`, async (t) => {
    let requests = 0
    const server = createServer((_req, res) => {
      requests++
      res.statusCode = legacy ? 503 : 200
      const timer = setTimeout(() => res.end('late'), delayMs)
      res.on('close', () => clearTimeout(timer))
    })
    server.listen(0, '127.0.0.1')
    await once(server, 'listening')
    t.after(() => {
      server.close()
      server.closeAllConnections()
    })
    const url = `http://127.0.0.1:${server.address().port}/`
    const start = performance.now()
    // Model a pre-5 Bash where both ends of the failed probe fall in the same whole second.
    const clock = legacy ? 'unset EPOCHREALTIME SECONDS; SECONDS=0;' : ''
    const script = `source scripts/dev/lib/http-wait.sh; ${clock} poll_http "$@"`
    const child = spawn('bash', ['-c', script, 'bash', url, String(seconds), pid], {
      cwd: REPOSITORY_ROOT,
      env: { PATH: process.env.PATH, TMPDIR: process.env.TMPDIR, CURL_HOME: REPOSITORY_ROOT },
      timeout: 6000,
    })
    const [code] = await once(child, 'close')
    const elapsed = performance.now() - start
    assert.equal(code, expected)
    assert.equal(requests, expected === 1 ? seconds : 1)
    if (expected === 1) assert.ok(elapsed >= seconds * 1000 - 50, `timed out early at ${elapsed}ms`)
    assert.ok(elapsed < limitMs, `waited ${elapsed}ms`)
  })
}

test('shared HTTP readiness distinguishes eventual success, timeout and an exited child', () => {
  // Stub only curl/sleep so polling and its return codes run without a server or wall-clock delay.
  const script = `
    source scripts/dev/lib/http-wait.sh
    count=0
    curl() { count=$((count + 1)); [ "$count" -ge 2 ]; }
    sleep() { :; }
    poll_http http://unused 3 || exit 11
    [ "$count" -eq 2 ] || exit 12
    curl() { return 1; }
    poll_http http://unused 2 && exit 13
    [ "$?" -eq 1 ] || exit 14
    poll_http http://unused 2 999999999 && exit 15
    [ "$?" -eq 2 ] || exit 16
  `
  const result = runBash(script)
  assert.equal(result.status, 0, output(result))
})
