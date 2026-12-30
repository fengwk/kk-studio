import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { publishLatest } from '../run-matrix.mjs'
import { REPOSITORY_ROOT } from '../../../tests/support/shell.mjs'

// 在隔离的 shell fixture 中记录两个 runner 的实参，不启动服务或触碰真实报告。
function runEntry(args, matrixExit = 0, syncExit = 0, customRoot = false, locked = false) {
  const root = mkdtempSync(path.join(tmpdir(), 'e2e-selection-'))
  try {
    const entry = path.join(root, 'run.sh')
    copyFileSync(path.join(REPOSITORY_ROOT, 'scripts/dev/verify/e2e/run.sh'), entry)
    if (locked) mkdirSync(path.join(root, 'reports/e2e/.publishing'), { recursive: true })
    writeFileSync(path.join(root, 'lib.sh'), `
# Use the actual module path: a symlink hides argv[1] entry-point collisions.
SCRIPT_DIR="$E2E_SCRIPT_DIR"
REPO_ROOT="$STUB_ROOT"
BACKEND_URL=http://backend
FRONTEND_URL=http://frontend
DAEMON_ENV_NAME=fixture
step() { :; }
die() { echo "ERROR: $*" >&2; exit 1; }
ensure_stack() { :; }
cleanup_owned_stack() { :; }
load_e2e_credential_names() { REAL_CREDENTIAL_VARS=(FIXTURE_CREDENTIAL); }
sync_e2e_provider_credentials() {
  printf '%s\\n' "$@" >> "$STUB_ROOT/sync-args"
  printf 'arbitrary sync result\\n'
  printf 'arbitrary sync error\\n' >&2
  return "$STUB_SYNC_EXIT"
}
e2e_studio_get() { printf '[]'; }
E2E_STUDIO_COOKIE=fixture
node() {
  local script="$1"
  shift
  case "$script" in
    */run-matrix.mjs)
      if [[ " $* " == *' --real '* && -v FIXTURE_CREDENTIAL ]]; then
        echo 'credential reached the matrix' >&2
        return 2
      fi
      printf '%s\\n' "$@" > "$STUB_ROOT/api-args"
      mkdir -p "$STUB_ROOT/reports/e2e/latest"
      local reports="\${E2E_REPORT_ROOT:-$STUB_ROOT/reports/e2e}"
      mkdir -p "$reports/latest" "$reports/run"
      echo old > "$STUB_ROOT/reports/e2e/latest/report.md"
      echo "$reports/run" > "$reports/LATEST_RUN.txt"
      echo API > "$reports/latest/report.md"
      echo API > "$reports/run/report.md"
      if [[ -n "\${E2E_UI_RUN_FILE:-}" ]]; then echo "$reports/run" > "$E2E_UI_RUN_FILE"; fi
      # B finishes after A generated its API report but before A starts UI.
      mkdir -p "$reports/other"
      echo B > "$reports/other/report.md"
      echo B > "$reports/latest/report.md"
      echo "$reports/other" > "$reports/LATEST_RUN.txt"
      return "$STUB_MATRIX_EXIT"
      ;;
    */lib/json-probe.mjs)
      # Like the real probe, drain the HTTP response before closing the pipe.
      cat >/dev/null
      printf '%s\\n' "$@" > "$STUB_ROOT/probe-args"
      printf 'ok\\n'
      ;;
    */ui-smoke.mjs)
      printf '%s\\n' "$@" > "$STUB_ROOT/ui-args"
      while [[ $1 != --report-dir ]]; do shift || return 1; done
      echo UI > "$2/ui-report.md"
      ;;
    --input-type=module) command node "$script" "$@" ;;
    *) return 1 ;;
  esac
}
`)
    const result = spawnSync('bash', [entry, ...args], {
      env: { PATH: process.env.PATH, STUB_ROOT: root, E2E_SCRIPT_DIR: path.join(REPOSITORY_ROOT, 'scripts/dev/verify/e2e'), ...(customRoot && { E2E_REPORT_ROOT: path.join(root, 'custom reports') }), STUB_MATRIX_EXIT: String(matrixExit),
        STUB_SYNC_EXIT: String(syncExit), FIXTURE_CREDENTIAL: 'synthetic' },
      encoding: 'utf8',
    })
    const readArgs = (name) => {
      try {
        return readFileSync(path.join(root, name), 'utf8').trim().split('\n')
      } catch (error) {
        if (error.code === 'ENOENT') return null
        throw error
      }
    }
    if (customRoot) {
      assert.deepEqual(readArgs('reports/e2e/latest/report.md'), ['old'])
      assert.deepEqual(readArgs('custom reports/other/report.md'), ['B'])
      assert.deepEqual(readArgs('custom reports/latest/report.md'), ['API', '', '---', '', 'UI'])
      assert.equal(readArgs('custom reports/LATEST_RUN.txt')[0], path.join(root, 'custom reports/run'))
      assert.deepEqual(readArgs('custom reports/run/report.md'), ['API', '', '---', '', 'UI'])
    }
    return { ...result, api: readArgs('api-args'), ui: readArgs('ui-args'), sync: readArgs('sync-args'), probe: readArgs('probe-args') }
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
}

test('a competing publisher cannot replace latest or the pointer under an active lock', t => {
  const root = mkdtempSync(path.join(tmpdir(), 'e2e-publish-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  for (const id of ['a', 'b']) {
    mkdirSync(path.join(root, id))
    writeFileSync(path.join(root, id, 'report.md'), id)
  }
  publishLatest(path.join(root, 'a'))
  mkdirSync(path.join(root, '.publishing'))
  assert.throws(() => publishLatest(path.join(root, 'b')), { code: 'EEXIST' })
  assert.equal(readFileSync(path.join(root, 'latest/report.md'), 'utf8'), 'a')
  assert.equal(readFileSync(path.join(root, 'LATEST_RUN.txt'), 'utf8').split('\n')[0], path.join(root, 'a'))
  assert.ok(existsSync(path.join(root, '.publishing')))
})

test('ordinary UI attaches only to the custom matrix report', () => {
  const result = runEntry(['--ui'], 0, 0, true)
  assert.doesNotMatch(result.stderr, /unknown arg/)
  assert.equal(result.status, 0, result.stderr)
})

test('UI publication failure blocks the shell entry', () => {
  const result = runEntry(['--ui'], 0, 0, false, true)
  assert.equal(result.status, 2)
  assert.match(result.stderr, /E2E report publication failed/)
  assert.doesNotMatch(result.stderr, /unknown arg/)
})

test('frontend ownership survives another run writing shared pid files', (t) => {
  const root = mkdtempSync(path.join(tmpdir(), 'frontend-owner-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const result = spawnSync('bash', ['-c', `
    source scripts/dev/verify/e2e/lib.sh
    lsof() { return 1; }
    test_env_unset_args() { :; }
    mkfifo "$WORK_DIR/ready"
    nohup() { echo "$BASHPID" > "$WORK_DIR/ready"; }
    wait_http_process() { read -r started < "$WORK_DIR/ready"; echo "$started" > "$WORK_DIR/started"; }
    e2e_studio_get() { :; }
    node() { :; }
    kill() { echo "$*" >> "$WORK_DIR/stops"; return 1; }
    other_run() { for name in backend daemon frontend; do echo 777 > "$WORK_DIR/$name.pid"; done; }
    cat() { other_run; command cat "$@"; }
    start_frontend
    other_run
    cleanup_owned_stack
  `], { cwd: REPOSITORY_ROOT, timeout: 5000, encoding: 'utf8', env: { PATH: process.env.PATH,
    E2E_WORK_DIR: root, E2E_STUDIO_COOKIE: 'fixture', DAEMON_ENV_NAME: 'fixture', BACKEND_JAR: 'fixture' } })
  assert.equal(result.status, 0, result.stderr)
  const read = name => readFileSync(path.join(root, name), 'utf8').trim()
  assert.equal(read('stops'), `-0 ${read('started')}`)
  for (const name of ['backend', 'daemon', 'frontend']) assert.equal(read(`${name}.pid`), '777')
})

test('parallel stacks own separate exit confirmations, frontend builds and cleanup PIDs', t => {
  const root = mkdtempSync(path.join(tmpdir(), 'stack-owner-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const stack = `
    source scripts/dev/verify/e2e/lib.sh
    log="$WORK_DIR/$1"
    lsof() { return 1; }
    reset_e2e_database() { :; }
    test_env_unset_args() { :; }
    e2e_studio_login() { echo fixture; }
    e2e_studio_get() { :; }
    node() { :; }
    env() {
      local out="\${@: -1}"
      [[ "$out" == "$STACK_WORK_DIR/"* ]] || return 1
      mkdir -p "$out"
      echo "$out" > "$log.build"
      echo "$log" > "$out/index.html"
    }
    nohup() {
      while (( $# )); do
        case "$1" in
          KK_STUDIO_EXIT_CONFIRMATION_DIRECTORY=*) echo "\${1#*=}" > "$log.exits" ;;
          --outDir) echo "$2" > "$log.preview" ;;
        esac
        shift
      done
      echo "$BASHPID" >&6
    }
    wait_http_process() { read -rt 3 pid_seen <&6; echo "$pid_seen" >> "$log.started"; }
    kill() {
      case "$1" in
        -0) [[ ! -f "$log.stopped-$2" ]] ;;
        -9) echo "unexpected force stop $2" >> "$log.stops" ;;
        *)
          [[ -f "$(<"$log.build")/index.html" ]] || echo premature >> "$log.stops"
          echo "$1" >> "$log.stops"
          touch "$log.stopped-$1" ;;
      esac
    }
    exec 6<>"$log.pid-ready"
    start_backend /fixture
    start_frontend
    echo ready >&3
    read -rt 6 release <&"$2"
    cleanup_owned_stack
  `
  // Both stacks reach readiness before A cleans up; B stays live until A exits.
  const result = spawnSync('bash', ['-ec', `
    mkfifo "$E2E_WORK_DIR"/{ready,a.release,b.release,a.pid-ready,b.pid-ready}
    exec 3<>"$E2E_WORK_DIR/ready" 4<>"$E2E_WORK_DIR/a.release" 5<>"$E2E_WORK_DIR/b.release"
    BACKEND_PORT=18101 FRONTEND_PORT=5101 bash -c "$STACK" bash a 4 & a=$!
    BACKEND_PORT=18102 FRONTEND_PORT=5102 bash -c "$STACK" bash b 5 & b=$!
    read -rt 4 ready <&3
    read -rt 4 ready <&3
    echo go >&4
    wait "$a"
    test -f "$(<"$E2E_WORK_DIR/b.build")/index.html"
    echo go >&5
    wait "$b"
  `], { cwd: REPOSITORY_ROOT, encoding: 'utf8', timeout: 10000, env: {
    PATH: process.env.PATH, STACK: stack, E2E_WORK_DIR: root, WITH_UI: 'true',
    DAEMON_ENV_NAME: 'fixture', BACKEND_JAR: 'fixture', KK_STUDIO_DB_URL: 'fixture',
  } })
  assert.equal(result.status, 0, result.stderr)
  const read = file => readFileSync(path.join(root, file), 'utf8').trim()
  for (const name of ['a', 'b']) {
    const started = read(`${name}.started`).split('\n')
    assert.equal(started.length, 2)
    assert.deepEqual(read(`${name}.stops`).split('\n'), started)
    assert.equal(read(`${name}.preview`), read(`${name}.build`))
    assert.equal(existsSync(read(`${name}.build`)), false)
    for (const key of ['exits', 'build']) assert.ok(read(`${name}.${key}`).startsWith(`${root}/`))
  }
  const directories = ['a.exits', 'b.exits', 'a.build', 'b.build'].map(read)
  assert.equal(new Set(directories).size, 4, directories.join('\n'))
})

test('UI cleanup waits for confirmed preview exit after forced stop', t => {
  const root = mkdtempSync(path.join(tmpdir(), 'forced-preview-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const result = spawnSync('bash', ['-ec', `
    source scripts/dev/verify/e2e/lib.sh
    OWNED_FRONTEND_PID=123
    OWNED_FRONTEND_DIST="$WORK_DIR/build"
    mkdir "$OWNED_FRONTEND_DIST"
    ticks=0
    forced=-1
    sleep() { (( ++ticks )); }
    kill() {
      [[ -d "$OWNED_FRONTEND_DIST" ]] || echo premature
      case "$1" in
        -0)
          if (( forced < 0 )); then return 0; fi
          if (( ticks == forced )); then echo exiting; return 0; fi
          echo exited
          return 1 ;;
        -9) (( ticks > 0 )) || echo premature; forced=$ticks; echo "KILL $2" ;;
        *) echo "TERM $1" ;;
      esac
    }
    cleanup_owned_stack
  `], { cwd: REPOSITORY_ROOT, encoding: 'utf8', timeout: 5000, env: {
    PATH: process.env.PATH, E2E_WORK_DIR: root, DAEMON_ENV_NAME: 'fixture', BACKEND_JAR: 'fixture',
  } })
  assert.equal(result.status, 0, result.stderr)
  assert.deepEqual(result.stdout.trim().split('\n'), ['TERM 123', 'KILL 123', 'exiting', 'exited'])
  assert.equal(existsSync(path.join(root, 'build')), false)
})

test('UI build remains available if the preview has not exited', t => {
  const root = mkdtempSync(path.join(tmpdir(), 'live-preview-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const result = spawnSync('bash', ['-ec', `
    source scripts/dev/verify/e2e/lib.sh
    trap cleanup_owned_stack EXIT
    lsof() { return 1; }
    test_env_unset_args() { :; }
    env() {
      local out="\${@: -1}"
      [[ "$out" == "$STACK_WORK_DIR/"* ]] || return 1
      mkdir -p "$out"
      echo "$out" > "$WORK_DIR/build"
      echo live > "$out/index.html"
    }
    nohup() { :; }
    wait_http_process() { :; }
    e2e_studio_get() { :; }
    node() { :; }
    kill() { return 0; }
    sleep() { :; }
    start_frontend
  `], { cwd: REPOSITORY_ROOT, encoding: 'utf8', timeout: 5000, env: {
    PATH: process.env.PATH, E2E_WORK_DIR: root, WITH_UI: 'true', E2E_STUDIO_COOKIE: 'fixture',
    DAEMON_ENV_NAME: 'fixture', BACKEND_JAR: 'fixture',
  } })
  assert.equal(result.status, 1, result.stderr)
  assert.match(result.stderr, /frontend still running/)
  const build = readFileSync(path.join(root, 'build'), 'utf8').trim()
  assert.equal(readFileSync(path.join(build, 'index.html'), 'utf8').trim(), 'live')
})

test('failed UI build removes only its partial output and preserves existing assets', t => {
  const root = mkdtempSync(path.join(tmpdir(), 'build failure-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const result = spawnSync('bash', ['-ec', `
    source scripts/dev/verify/e2e/lib.sh
    trap cleanup_owned_stack EXIT
    lsof() { return 1; }
    test_env_unset_args() { :; }
    kill() { return 1; }
    nohup() { echo unexpected > "$WORK_DIR/launched"; }
    mkdir -p "$STACK_WORK_DIR/frontend-dist" "$STACK_WORK_DIR/execution-exits"
    echo "$STACK_WORK_DIR" > "$WORK_DIR/stack"
    echo original > "$STACK_WORK_DIR/frontend-dist/index.html"
    echo journal > "$STACK_WORK_DIR/execution-exits/record"
    env() {
      local out="\${@: -1}"
      [[ "$out" == "$STACK_WORK_DIR/"* ]] || return 1
      mkdir -p "$out"
      echo "$out" > "$WORK_DIR/build"
      echo partial > "$out/index.html"
      return 1
    }
    start_frontend
  `], { cwd: REPOSITORY_ROOT, encoding: 'utf8', timeout: 5000, env: {
    PATH: process.env.PATH, E2E_WORK_DIR: root, WITH_UI: 'true', DAEMON_ENV_NAME: 'fixture', BACKEND_JAR: 'fixture',
  } })
  assert.equal(result.status, 1, result.stderr)
  assert.match(result.stderr, /Frontend build failed/)
  const read = file => readFileSync(file, 'utf8').trim()
  const stack = read(path.join(root, 'stack'))
  assert.equal(existsSync(path.join(root, 'launched')), false)
  assert.equal(read(path.join(stack, 'frontend-dist/index.html')), 'original')
  assert.equal(read(path.join(stack, 'execution-exits/record')), 'journal')
  assert.equal(existsSync(read(path.join(root, 'build'))), false)
})

test('only forwards UI ids to UI and supports mixed, UI-only, and API-only selection', () => {
  // 显式选择必须收窄两个矩阵，不能运行未请求的 UI 用例。
  const mixed = runEntry(['--ui', '--only', 'session.attachment_unknown_file', '--only', 'ui.chat-space.smoke'])
  assert.equal(mixed.status, 0, mixed.stderr)
  assert.deepEqual(mixed.api.slice(-4), ['--only', 'session.attachment_unknown_file', '--only', 'ui.chat-space.smoke'])
  assert.deepEqual(mixed.ui.slice(-2), ['--only', 'ui.chat-space.smoke'])
  assert.ok(!mixed.ui.includes('session.attachment_unknown_file'))
  assert.ok(!mixed.api.includes('--ui-only'))

  const ui = runEntry(['--ui', '--only', 'ui.agents.page_loads'])
  assert.equal(ui.status, 0, ui.stderr)
  assert.deepEqual(ui.api.slice(-3), ['--only', 'ui.agents.page_loads', '--ui-only'])
  assert.deepEqual(ui.ui.slice(-2), ['--only', 'ui.agents.page_loads'])

  const api = runEntry(['--ui', '--only', 'session.attachment_unknown_file'])
  assert.equal(api.status, 0, api.stderr)
  assert.equal(api.ui, null)

  const all = runEntry(['--ui'])
  assert.equal(all.status, 0, all.stderr)
  assert.ok(!all.ui.includes('--only'))
})

test('real model is forwarded to both runners, sync and readiness, while free mode never syncs', () => {
  // 本地替身记录生产入口的实际实参，不启动栈。
  const selection = ['--real-model', 'openai_responses']
  const run = runEntry([...selection, '--ui'])
  assert.equal(run.status, 0, run.stderr)
  assert.deepEqual(run.api.slice(-3), ['--real', ...selection])
  assert.deepEqual(run.ui.slice(-3), ['--real', ...selection])
  assert.deepEqual(run.sync, selection)
  assert.deepEqual(run.probe, ['providers-ready', selection[1]])
  const all = runEntry(['--real', '--ui'])
  assert.equal(all.status, 0, all.stderr)
  assert.deepEqual(all.probe, ['providers-ready'])
  assert.ok(all.api.includes('--real') && all.ui.includes('--real'))
  assert.ok(!all.api.includes('--real-model') && !all.ui.includes('--real-model'))
  const free = runEntry(['--ui'])
  assert.equal(free.sync, null)
  assert.equal(free.probe, null)
  assert.ok(!free.api.includes('--real') && !free.ui.includes('--real'))
})

test('results-only forwards both modes and suppresses the synchronizer without swallowing its exit', () => {
  const args = ['--results-only', '--real-model', 'openai_responses', '--ui']
  const run = runEntry(args)
  assert.equal(run.status, 0)
  assert.ok(run.api.includes('--results-only') && run.ui.includes('--results-only'))
  assert.deepEqual(run.sync, ['--real-model', 'openai_responses'])
  assert.doesNotMatch(run.stdout + run.stderr, /arbitrary sync/)
  const failed = runEntry(args, 0, 37)
  assert.equal(failed.status, 37)
  assert.equal(failed.api, null)
  assert.equal(failed.ui, null)
  assert.doesNotMatch(failed.stdout + failed.stderr, /arbitrary sync/)
  const ordinary = runEntry(args.slice(1), 0, 37)
  assert.equal(ordinary.status, 37)
  assert.match(ordinary.stdout, /arbitrary sync result/)
  assert.match(ordinary.stderr, /arbitrary sync error/)
  const free = runEntry(['--results-only'])
  assert.notEqual(free.status, 0)
  assert.equal(free.api, null)
  assert.equal(free.sync, null)
})

test('strict Studio launch overrides both Logback initialization paths without touching existing logs', () => {
  const root = mkdtempSync(path.join(tmpdir(), 'e2e-logback-'))
  try {
    const scripts = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/e2e')
    const log = path.join(root, 'backend.log')
    const config = path.join(scripts, 'logback-results-only.xml')
    writeFileSync(log, 'previous diagnostics')
    const shell = `
source "$SCRIPTS/lib.sh"
lsof() { return 1; }
reset_e2e_database() { :; }
wait_http_process() { :; }
e2e_studio_login() { printf fixture; }
nohup() {
  for arg in "$@"; do
    case "$arg" in
      -Dlogback.configurationFile=*|--logging.config=*)
        printf '%s\\n' "$arg" >> "$WORK_DIR/logging-args"
        ;;
    esac
  done
  printf 'backend stdout\\n'
  printf 'backend stderr\\n' >&2
}
start_backend /unused-fixture-jdk
wait "$OWNED_BACKEND_PID"
`
    const run = (resultsOnly) => spawnSync('bash', ['-c', shell], {
      env: { PATH: process.env.PATH, SCRIPTS: scripts, E2E_WORK_DIR: root, RESULTS_ONLY: resultsOnly,
        KK_STUDIO_DB_URL: 'jdbc:fixture', LOGGING_CONFIG: 'file:ignored.xml', LOGGING_FILE_PATH: root },
      encoding: 'utf8',
    })
    const strict = run('true')
    assert.equal(strict.status, 0, strict.stderr)
    assert.doesNotMatch(strict.stdout + strict.stderr, /backend std/)
    assert.equal(readFileSync(log, 'utf8'), 'previous diagnostics')
    assert.equal(readFileSync(path.join(root, 'logging-args'), 'utf8'),
      `-Dlogback.configurationFile=${config}\n--logging.config=file:${config}\n`)
    assert.match(readFileSync(config, 'utf8'), /<configuration>\s*<root level="OFF"\/>\s*<\/configuration>/)
    const ordinary = run('false')
    assert.equal(ordinary.status, 0, ordinary.stderr)
    assert.equal(readFileSync(log, 'utf8'), 'backend stdout\nbackend stderr\n')
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('UI selection without --ui fails before startup', () => {
  // 防止拼漏能力开关后空跑并误报成功。
  const result = runEntry(['--only', 'ui.agents.page_loads'])
  assert.notEqual(result.status, 0)
  assert.match(result.stderr, /UI case selection requires --ui/)
  assert.equal(result.api, null)
  assert.equal(result.ui, null)
})

test('a matrix selection error does not attach UI results to an old report', () => {
  // API 选择或启动失败时不能继续写入可能属于上一次运行的报告。
  const result = runEntry(['--ui', '--only', 'ui.agents.page_loads'], 2)
  assert.equal(result.status, 2)
  assert.equal(result.ui, null)
})

test('API runner permits an empty selection only for explicitly selected UI cases', () => {
  const runner = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/e2e/run-matrix.mjs')
  for (const args of [
    ['--only', 'ui.nonexistent'],
    ['--ui-only'],
    ['--ui-only', '--only', 'not-an-api-case'],
  ]) {
    const result = spawnSync(process.execPath, [runner, ...args], { encoding: 'utf8' })
    assert.notEqual(result.status, 0, args.join(' '))
    assert.match(result.stderr, /No cases selected|--ui-only requires only UI case ids/)
  }
  // 混选时即使另一个 API ID 有效，也不能静默忽略拼错的 ID。
  const mixed = spawnSync(process.execPath, [
    runner, '--only', 'session.attachment_unknown_file', '--only', 'not-an-api-case', '--only', 'ui.agents.page_loads',
  ], { encoding: 'utf8' })
  assert.notEqual(mixed.status, 0)
  assert.match(mixed.stderr, /unknown API case id: not-an-api-case/)
})
