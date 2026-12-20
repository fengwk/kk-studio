/** scripts/dev/app.sh loads the external data-plane file only when asked, and fails closed. */

import assert from 'node:assert/strict'
import { chmodSync, existsSync, mkdirSync, readdirSync, symlinkSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import test from 'node:test'

import { functionBody, readText, runBash, shellQuote } from './support/shell.mjs'
import {
  DEV_SCRIPT,
  REQUIRED_KEYS,
  SHARED_PREVIEW_TEMPLATE,
  VALUE_PREFIX,
  cleanPreviewEnvironment,
  placeholderConfig,
  runDevScript,
  sourceDevScript,
  withTempDir,
  writeConfig,
} from './support/shared-preview.mjs'

const output = (result) => result.stdout + result.stderr

test('test intent: generic use without a config file is unchanged and reads no file', () => {
  const result = sourceDevScript('printf "%s\\n" "$SPRING_PROFILE" "$BACKEND_PORT" "$FRONTEND_PORT"')
  assert.equal(result.status, 0, output(result))
  assert.deepEqual(result.stdout.split(/\s+/).filter(Boolean), ['e2e', '18080', '5173'])
  assert.ok(!result.stdout.includes(VALUE_PREFIX))
})

test('test intent: allowed values reach only an explicit backend child', () => {
  // Parsed values stay shell-private until the Backend handoff and are then unexported.
  const passwordKey = 'KK_STUDIO_DB_PASSWORD'
  withTempDir((temporary) => {
    const config = writeConfig(
      temporary,
      placeholderConfig().replace(`${passwordKey}=fixture-value-kk_studio_db_password`, `${passwordKey}=pa=ss=word`),
    )
    const result = sourceDevScript(
      `if printenv ${passwordKey} >/dev/null; then echo PRE_EXPORTED; fi\n` +
        'set_loaded_shared_preview_env_exported true\n' +
        `bash -c 'printf "CHILD:%s\\\\n" "$${passwordKey}"'\n` +
        'set_loaded_shared_preview_env_exported false\n' +
        `if printenv ${passwordKey} >/dev/null; then echo POST_EXPORTED; fi\n` +
        `printf "RESULT:%s\\n" "$${passwordKey}"`,
      { SHARED_PREVIEW_ENV_FILE: config },
    )
    assert.equal(result.status, 0, output(result))
    // 只按第一个 `=` 拆分，值按字面量读取，不做任何 shell 求值。
    assert.ok(result.stdout.includes('CHILD:pa=ss=word'))
    assert.ok(result.stdout.includes('RESULT:pa=ss=word'))
    assert.ok(result.stdout.includes('values not printed'))
    assert.ok(!result.stdout.includes('PRE_EXPORTED'))
    assert.ok(!result.stdout.includes('POST_EXPORTED'))
  })
})

test('test intent: start exports the data plane only around the backend fork', () => {
  // Maven/npm/Vite must not inherit the owner-only data-plane credentials.
  const start = functionBody(DEV_SCRIPT, 'start_all')
  const handoff = functionBody(DEV_SCRIPT, 'run_backend_detached')

  assert.ok(start.includes('run_backend_detached "$BACKEND_LOG"'))
  assert.ok(start.includes('run_detached "$FRONTEND_LOG"'))
  assert.ok(!start.includes('run_backend_detached "$FRONTEND_LOG"'))
  assert.ok(handoff.includes('set_loaded_shared_preview_env_exported true'))
  assert.ok(handoff.includes('run_detached "$log_file" "$@"'))
  assert.ok(handoff.includes('set_loaded_shared_preview_env_exported false'))
})

test('test intent: CRLF line endings do not leak into values', () => {
  withTempDir((temporary) => {
    const config = writeConfig(
      temporary,
      placeholderConfig()
        .replace('KK_STUDIO_DB_USER=fixture-value-kk_studio_db_user', 'KK_STUDIO_DB_USER=crlf-user')
        .replace(/\n/g, '\r\n'),
    )
    const result = sourceDevScript('printf "RESULT:[%s]" "$KK_STUDIO_DB_USER"', { SHARED_PREVIEW_ENV_FILE: config })
    assert.equal(result.status, 0, output(result))
    assert.ok(result.stdout.includes('RESULT:[crlf-user]'))
  })
})

test('test intent: file requirements are enforced before parsing', () => {
  // Absolute path, regular non-symlink file, owner-only mode and owner are all checked.
  withTempDir((root) => {
    const valid = writeConfig(root, placeholderConfig())

    const relative = runBash(`source ${shellQuote(DEV_SCRIPT)}\n:`, {
      cwd: root,
      env: { ...cleanPreviewEnvironment(), SHARED_PREVIEW_ENV_FILE: 'shared-preview.env' },
    })
    assert.notEqual(relative.status, 0)
    assert.ok(relative.stderr.includes('absolute path'))

    const missing = sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: path.join(root, 'missing.env') })
    assert.notEqual(missing.status, 0)
    assert.ok(missing.stderr.includes('existing regular file'))

    const directory = sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: root })
    assert.notEqual(directory.status, 0)
    assert.ok(directory.stderr.includes('existing regular file'))

    const link = path.join(root, 'linked.env')
    symlinkSync(valid, link)
    const linked = sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: link })
    assert.notEqual(linked.status, 0)
    assert.ok(linked.stderr.includes('symbolic link'))

    for (const mode of [0o640, 0o604, 0o666]) {
      chmodSync(valid, mode)
      const result = sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: valid })
      assert.notEqual(result.status, 0, `mode ${mode.toString(8)} must be rejected`)
      assert.ok(result.stderr.includes('group or other permissions'))
    }
    chmodSync(valid, 0o600)
  })
})

test('test intent: a config owned by another user is rejected (stat is simulated)', () => {
  withTempDir((root) => {
    const config = writeConfig(root, placeholderConfig())
    const binDir = path.join(root, 'bin')
    mkdirSync(binDir)
    // 只替换属主查询结果，权限查询仍走真实 stat，因此失败必须来自属主校验。
    const shim = path.join(binDir, 'stat')
    writeFileSync(
      shim,
      '#!/usr/bin/env bash\n' +
        'if [ "$1" = "-c" ] && [ "$2" = "%u" ]; then\n' +
        '  printf "%s\\n" "$(( $(id -u) + 1 ))"\n' +
        '  exit 0\n' +
        'fi\n' +
        'exec /usr/bin/stat "$@"\n',
    )
    chmodSync(shim, 0o755)

    const result = sourceDevScript(':', {
      SHARED_PREVIEW_ENV_FILE: config,
      PATH: `${binDir}${path.delimiter}${process.env.PATH}`,
    })
    assert.notEqual(result.status, 0)
    assert.ok(result.stderr.includes('owned by the current user'))
    assert.ok(!output(result).includes(VALUE_PREFIX))
  })
})

test('test intent: malformed and unknown keys fail without echoing the line', () => {
  withTempDir((root) => {
    const malformedMarker = 'malformed-marker-value'
    const malformed = writeConfig(root, `# comment\n${malformedMarker}\n`, { name: 'malformed.env' })
    let result = sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: malformed })
    assert.notEqual(result.status, 0)
    assert.ok(result.stderr.includes('malformed SHARED_PREVIEW_ENV_FILE line 2'))
    assert.ok(!output(result).includes(malformedMarker))

    const unknownValue = 'unknown-marker-value'
    const unknown = writeConfig(root, `KK_STUDIO_NOT_ALLOWED=${unknownValue}\n`, { name: 'unknown.env' })
    result = sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: unknown })
    assert.notEqual(result.status, 0)
    assert.ok(result.stderr.includes('unknown key on SHARED_PREVIEW_ENV_FILE line 1: KK_STUDIO_NOT_ALLOWED'))
    assert.ok(!output(result).includes(unknownValue))
  })
})

test('test intent: an external config requires complete data and a prod-only execution role', () => {
  // The file itself activates all data and role validation, without a separate preview switch.
  withTempDir((root) => {
    const good = writeConfig(root, placeholderConfig(), { name: 'good.env' })

    let result = sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: good })
    assert.equal(result.status, 0, output(result))

    const omitted = writeConfig(root, placeholderConfig({ omit: ['KK_STUDIO_STORAGE_S3_SECRET_KEY'] }), {
      name: 'omitted.env',
    })
    result = sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: omitted })
    assert.notEqual(result.status, 0)
    assert.ok(result.stderr.includes('KK_STUDIO_STORAGE_S3_SECRET_KEY'))

    const emptied = writeConfig(root, placeholderConfig({ empty: ['KK_STUDIO_DB_PASSWORD'] }), {
      name: 'emptied.env',
    })
    result = sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: emptied })
    assert.notEqual(result.status, 0)
    assert.ok(result.stderr.includes('KK_STUDIO_DB_PASSWORD'))

    const noDatabase = writeConfig(
      root,
      placeholderConfig().replace(
        `jdbc:postgresql://${VALUE_PREFIX}host/${VALUE_PREFIX}database`,
        `jdbc:postgresql://${VALUE_PREFIX}host`,
      ),
      { name: 'no-database.env' },
    )
    result = sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: noDatabase })
    assert.notEqual(result.status, 0)
    assert.ok(result.stderr.includes('explicit database name'))
    assert.ok(!output(result).includes(VALUE_PREFIX))

    for (const [override, expected] of [
      [{ SPRING_PROFILES_ACTIVE: 'e2e' }, 'SPRING_PROFILES_ACTIVE=prod'],
      [{ SPRING_FLYWAY_ENABLED: 'true' }, 'SPRING_FLYWAY_ENABLED=false'],
      [{ KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED: 'true' }, 'KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED=false'],
    ]) {
      result = sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: good, ...override })
      assert.notEqual(result.status, 0)
      assert.ok(result.stderr.includes(expected), expected)
    }
  })
})

test('test intent: direct app start rejects a missing role before stopping or starting processes', () => {
  // Missing role settings leave existing PID files untouched and prevent process launches.
  withTempDir((root) => {
    const config = writeConfig(root, placeholderConfig())
    const workDir = path.join(root, 'runtime')
    mkdirSync(workDir)
    const backendPid = path.join(workDir, 'backend.pid')
    const frontendPid = path.join(workDir, 'frontend.pid')
    writeFileSync(backendPid, 'not-a-process\n')
    writeFileSync(frontendPid, 'also-not-a-process\n')

    const binDir = path.join(root, 'bin')
    const processLog = path.join(root, 'process-start.log')
    mkdirSync(binDir)
    for (const command of ['java', 'mvn', 'npm']) {
      const fake = path.join(binDir, command)
      writeFileSync(fake, `#!/usr/bin/env bash\nprintf '%s\\n' ${command} >> '${processLog}'\nexit 99\n`)
      chmodSync(fake, 0o755)
    }
    const missingRoleCases = [
      [{}, 'SPRING_PROFILES_ACTIVE=prod'],
      [{ SPRING_PROFILES_ACTIVE: 'prod', KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED: 'false' }, 'SPRING_FLYWAY_ENABLED=false'],
      [{ SPRING_PROFILES_ACTIVE: 'prod', SPRING_FLYWAY_ENABLED: 'false' }, 'KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED=false'],
    ]
    for (const [role, diagnostic] of missingRoleCases) {
      const result = runDevScript(['start'], {
        SHARED_PREVIEW_ENV_FILE: config,
        DEV_WORK_DIR: workDir,
        DEV_KILL_PORTS: 'false',
        JAVA_HOME_21: root,
        PATH: `${binDir}${path.delimiter}${process.env.PATH}`,
        ...role,
      })
      assert.notEqual(result.status, 0)
      assert.ok(result.stderr.includes(diagnostic), output(result))
      assert.equal(readText(backendPid), 'not-a-process\n')
      assert.equal(readText(frontendPid), 'also-not-a-process\n')
      assert.deepEqual(readdirSync(workDir).sort(), ['backend.pid', 'frontend.pid'])
      assert.equal(existsSync(processLog), false, 'no managed process command may start before role validation')
    }
  })
})

test('test intent: config values are never printed on success or failure', () => {
  withTempDir((root) => {
    const good = writeConfig(root, placeholderConfig(), { name: 'good.env' })
    const scenarios = [
      { SHARED_PREVIEW_ENV_FILE: good },
      { SHARED_PREVIEW_ENV_FILE: path.join(root, 'missing.env') },
      { SHARED_PREVIEW_ENV_FILE: good, SPRING_PROFILES_ACTIVE: 'e2e', SPRING_FLYWAY_ENABLED: 'true' },
    ]
    for (const overrides of scenarios) {
      const combined = output(sourceDevScript(':', overrides))
      assert.ok(!combined.includes(VALUE_PREFIX), JSON.stringify(overrides))
      // 失败场景连键名都不能夹带值，成功场景也不能把值打印出来。
      assert.doesNotMatch(combined, /=fixture-value-/)
    }
    const readable = writeConfig(root, placeholderConfig(), { name: 'readable.env', mode: 0o604 })
    assert.ok(!output(sourceDevScript(':', { SHARED_PREVIEW_ENV_FILE: readable })).includes(VALUE_PREFIX))
  })
})

test('test intent: the tracked template holds names only and points at the owner-only path', () => {
  const template = readText(SHARED_PREVIEW_TEMPLATE)
  for (const key of REQUIRED_KEYS) {
    assert.match(template, new RegExp(`^${key}=$`, 'm'), `${key} must be an empty placeholder`)
  }
  assert.ok(template.includes('.config/kk-studio/shared-preview.env'))
  assert.ok(template.includes('SHARED_PREVIEW_ENV_FILE'))
  assert.doesNotMatch(template, /https?:\/\//)
  assert.doesNotMatch(template, /^\s*(?:export\s+)?[A-Z_]+=\S+/m)
})
