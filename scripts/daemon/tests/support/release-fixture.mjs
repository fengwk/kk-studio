/**
 * Local fixtures for Daemon release archives and Unix installation tests. No fixture contacts
 * the network or registers a real service: curl and service managers are replaced by local shims.
 */

import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'

import { repositoryRoot } from '../../../dev/lib/repo-root.mjs'
import { treeEntries, writeTarGz } from './tar.mjs'

export const DAEMON_VERSION = '1.1.1'
export const RELEASE_TAG = `v${DAEMON_VERSION}`
export const RELEASE_BASE = 'https://github.com/fengwk/kk-studio/releases'
// TEST_BASH lets an isolated Bash 3.2 build run the same suite. Production and CI keep /bin/bash.
export const SYSTEM_BASH = process.env.TEST_BASH || '/bin/bash'

export const REPOSITORY_ROOT = repositoryRoot()
const TESTS_DIR = path.join(REPOSITORY_ROOT, 'scripts/daemon/tests')
const PTY_RUN = path.join(TESTS_DIR, 'support/pty_run.py')
const SCRIPTS_DIR = path.join(REPOSITORY_ROOT, 'scripts/daemon')

export const SELECTOR = '11111111-1111-4111-8111-111111111111.9007199254740993'
export const SECOND_SELECTOR = '22222222-2222-4222-8222-222222222222.9007199254740993'

export function writeExecutable(file, content) {
  mkdirSync(path.dirname(file), { recursive: true })
  writeFileSync(file, content)
  chmodSync(file, 0o755)
}

export function writeText(file, content, mode = 0o600) {
  mkdirSync(path.dirname(file), { recursive: true })
  writeFileSync(file, content)
  chmodSync(file, mode)
}

export const sha256Of = (file) => createHash('sha256').update(readFileSync(file)).digest('hex')

const CURL_SHIM = `#!${process.execPath}
const fs = require('node:fs')
const path = require('node:path')

const args = process.argv.slice(2)
if (process.env.FAKE_CURL_LOG) {
  fs.appendFileSync(process.env.FAKE_CURL_LOG, JSON.stringify(args) + '\\n')
}
if (process.env.FAKE_SERVICE_STATE) {
  fs.appendFileSync(path.join(process.env.FAKE_SERVICE_STATE, 'child-env'), ('KK_STUDIO_BIND_CODE' in process.env ? 'present' : 'absent') + '\\n')
}
let url = null
let output = null
let writeOut = false
for (let i = 0; i < args.length; i += 1) {
  const arg = args[i]
  if (arg === '--output') {
    i += 1
    output = args[i]
  } else if (arg === '--write-out') {
    i += 1
    writeOut = true
  } else if (arg.startsWith('--output=')) {
    output = arg.slice('--output='.length)
  } else if (!arg.startsWith('-')) {
    url = arg
  }
}

const base = process.env.FAKE_RELEASE_BASE
if (url === null) {
  process.exit(22)
}
if (url === base + '/latest') {
  process.stdout.write(base + '/tag/' + process.env.FAKE_TAG)
  process.exit(0)
}
if (writeOut) {
  process.exit(22)
}
const source = path.join(process.env.FAKE_HTTP_DIR, url.split('/').pop())
if (!fs.existsSync(source) || !fs.statSync(source).isFile() || output === null) {
  process.stderr.write('fake curl: no fixture for ' + url + '\\n')
  process.exit(22)
}
fs.copyFileSync(source, output)
`

const asResult = (completed) => ({ status: completed.status, stdout: completed.stdout, stderr: completed.stderr })

/**
 * A fake host for `scripts/daemon/install.sh`.
 *
 * The installer still performs its real ownership/permission checks, SHA256 verification,
 * bound-card check ordering and atomic program publication; only network and service managers are
 * local shims, so no real service is registered or touched.
 */
export class InstallFixture {
  constructor(root, { hostOs = 'Linux', machine = 'x86_64' } = {}) {
    this.root = root
    this.script = path.join(SCRIPTS_DIR, 'install.sh')
    this.hostOs = hostOs
    this.machine = machine
    this.bindir = path.join(root, 'bin')
    this.httpDir = path.join(root, 'http')
    this.home = path.join(root, 'home')
    this.state = path.join(root, 'state')
    for (const directory of [this.bindir, this.httpDir, this.home, this.state]) {
      mkdirSync(directory, { recursive: true })
    }

    writeExecutable(path.join(this.bindir, 'curl'), CURL_SHIM)
    writeExecutable(path.join(this.bindir, 'uname'), this.unameShim())
    // Lock polling waits for a real child process, unlike simulated service stability checks.
    writeExecutable(path.join(this.bindir, 'sleep'), `#!/bin/sh
if [ "$1" = 0.1 ]; then exec /bin/sleep "$@"; fi
if [ -f "$FAKE_CARD_WORK/managed-live" ]; then
  version=$("$FAKE_CARD_WORK/../lib/kk-cli" --version 2>/dev/null)
  version=\${version#kk-cli }
  version=\${FAKE_MARKER_VERSION:-$version}
  if [ -n "$FAKE_MUTATE_STATE_FILE" ] && [ ! -f "$FAKE_SERVICE_STATE/state-mutated" ]; then
    printf 'candidate-state\\n' > "$FAKE_MUTATE_STATE_FILE"
    [ -z "$FAKE_MUTATE_TOKEN_FILE" ] || printf 'candidate-token\n' > "$FAKE_MUTATE_TOKEN_FILE"
    [ -z "$FAKE_MUTATE_WORKSPACE_FILE" ] || printf 'candidate-workspace\n' > "$FAKE_MUTATE_WORKSPACE_FILE"
    : > "$FAKE_SERVICE_STATE/state-mutated"
  fi
  [ "$FAKE_WITHHOLD_LIVE" = 1 ] && exit 0
  printf '%s %s %s %s\\n' "$version" "$FAKE_SERVICE_PID" "$FAKE_SERVICE_GENERATION" "$(date +%s)" > "$FAKE_CARD_WORK/.managed-live.tmp"
  chmod 600 "$FAKE_CARD_WORK/.managed-live.tmp"
  mv -f "$FAKE_CARD_WORK/.managed-live.tmp" "$FAKE_CARD_WORK/managed-live"
fi
exit 0
`)
    if (hostOs === 'Linux') {
      writeExecutable(path.join(this.bindir, 'systemctl'), SYSTEMCTL_SHIM)
      writeExecutable(path.join(this.bindir, 'journalctl'), `#!/bin/sh
case "$*" in
  *"--show-cursor"*)
    [ "$FAKE_NO_CURSOR" = 1 ] && exit 0
    printf '%s\\n' '-- cursor: fixture-cursor' ;;
  *"--after-cursor fixture-cursor"*)
    printf '%s\\n' "$FAKE_CURRENT_JOURNAL"
    [ "$FAKE_JOURNAL_FAIL" = 1 ] && exit 1 ;;
  *) printf '%s\\n' 'daemon failed: environment registration is rejected: invalid registration token old-secret' ;;
esac
exit 0
`)
    } else {
      writeExecutable(path.join(this.bindir, 'launchctl'), LAUNCHCTL_SHIM)
      writeExecutable(path.join(this.bindir, 'plutil'), PLUTIL_SHIM)
      writeExecutable(path.join(this.bindir, 'sysctl'), `#!/bin/sh
[ "$1" = -n ] && [ "$2" = kern.boottime ] || exit 1
printf '{ sec = 123456, usec = 0 }\\n'
`)
    }

    this.asset = `kk-cli-${RELEASE_TAG}-${this.releaseOs}-${this.releaseArch}.tar.gz`
    const archive = path.join(this.httpDir, this.asset)
    this.buildArchive(archive)
    writeText(path.join(this.httpDir, `${this.asset}.sha256`), `${sha256Of(archive)}  ${this.asset}\n`, 0o644)
  }

  get releaseOs() {
    return this.hostOs === 'Linux' ? 'linux' : 'macos'
  }

  get releaseArch() {
    return ['x86_64', 'amd64'].includes(this.machine) ? 'amd64' : 'arm64'
  }

  buildArchive(file, platform = null, version = DAEMON_VERSION, binaryPath = null) {
    const key = platform ?? `${this.releaseOs}-${this.releaseArch}`
    const binary = key.startsWith('windows-') ? 'kk-cli.exe' : 'kk-cli'
    const work = mkdtempSync(path.join(this.root, 'archive-src-'))
    try {
      const fakeDaemon = `#!/bin/sh
if [ "\${KK_STUDIO_BIND_CODE+x}" = x ]; then printf 'present\\n' >> "$FAKE_SERVICE_STATE/child-env"; else printf 'absent\\n' >> "$FAKE_SERVICE_STATE/child-env"; fi
case "$1" in
  --version) printf 'kk-cli %s\\n' "\${FAKE_DAEMON_VERSION:-${version}}" ;;
  daemon)
    case "$2" in
      bind)
        printf '%s\\n' "bind $*" >> "$FAKE_SERVICE_STATE/events"
        printf '%s\\n' "$*" >> "$FAKE_SERVICE_STATE/daemon-argv.txt"
        { [ "$#" -eq 6 ] || { [ "$#" -eq 7 ] && [ "$7" = --install-lock-held ]; }; } &&
          [ "$3" = --studio ] && [ "$5" = --env ] || exit 2
        bind_root="$HOME/.kk-studio/environments/$6"
        if [ -d "$bind_root" ]; then
          [ -f "$bind_root/daemon.json" ] && [ ! -L "$bind_root/daemon.json" ] &&
            [ -f "$bind_root/daemon.token" ] && [ ! -L "$bind_root/daemon.token" ] || exit 2
        fi
        IFS= read -r bind_code || exit 2
        [ -n "$bind_code" ] || exit 2
        [ "$FAKE_BIND_FAIL" = invalid ] && { printf '%s\\n' 'BIND_CODE_INVALID: ask Studio for a new binding code' >&2; exit 1; }
        if [ "$FAKE_BIND_FAIL" = malicious ]; then printf 'BIND_FAILED: rejected code %s\\n' "$bind_code" >&2; exit 1; fi
        mkdir -p "$bind_root" || exit 1
        printf '{"deploymentId":"%s","environmentId":"%s","bound":true}\\n' "\${6%.*}" "\${6#*.}" > "$bind_root/daemon.json" &&
          printf 'fixture-bound-credential\\n' > "$bind_root/daemon.token"
        ;;
      start)
        printf 'daemon start %s version=' "$*" >> "$FAKE_SERVICE_STATE/events"
        "$HOME/.kk-studio/environments/$3/lib/kk-cli" --version >> "$FAKE_SERVICE_STATE/events"
        ;;
      check)
        printf '%s\\n' "check $*" >> "$FAKE_SERVICE_STATE/events"
        [ "$#" -eq 3 ] || exit 2
        printf '%s\\n' "$3" >> "$FAKE_SERVICE_STATE/checks"
        [ "$FAKE_CHECK_FAIL" = 1 ] && exit 1
        [ -f "$HOME/.kk-studio/environments/$3/daemon.json" ] &&
          [ ! -L "$HOME/.kk-studio/environments/$3/daemon.json" ] &&
          [ -f "$HOME/.kk-studio/environments/$3/daemon.token" ] &&
          [ ! -L "$HOME/.kk-studio/environments/$3/daemon.token" ] || exit 1 ;;
      *) exit 2 ;;
    esac ;;
  install-lock)
    case "$2" in
      hold)
        printf '%s\\n' "lock hold $3" >> "$FAKE_SERVICE_STATE/events"
        if [ "$FAKE_DAEMON_BUSY" = 1 ]; then exit 75; fi
        printf 'locked\\n'; cat >/dev/null ;;
      wait)
        [ "$FAKE_DAEMON_LOCKED" = 1 ] && exit 76
        printf '%s\\n' 'runtime lock released' >> "$FAKE_SERVICE_STATE/events"
        exit 0 ;;
      *) exit 2 ;;
    esac ;;
  *) exit 1 ;;
esac
`
      writeExecutable(path.join(work, binary), binaryPath ? readFileSync(binaryPath) : fakeDaemon)
      writeText(path.join(work, 'runtime/code-server/out/node/entry.js'), '// bundled IDE runtime\\n', 0o644)
      for (const name of ['extension.cjs', 'bridge.cjs', 'documents.cjs', 'framing.cjs', 'host-actions.cjs', 'package.json']) {
        writeText(path.join(work, `ide-extension/${name}`), `// IDE extension ${name}\\n`, 0o644)
      }
      writeText(path.join(work, 'runtime-manifest.json'), `{"daemonVersion":"${version}","codeServer":{"${key}":{}}}\n`, 0o644)
      writeText(path.join(work, 'LICENSE'), 'Apache License\\n', 0o644)
      writeText(path.join(work, 'THIRD_PARTY_NOTICES'), 'daemon notices\\n', 0o644)
      const entries = treeEntries(work, '.').slice(1).map((entry) => ({ ...entry, name: entry.name.replace(/^\.\//, '') }))
      writeTarGz(file, entries)
    } finally {
      rmSync(work, { recursive: true, force: true })
    }
  }

  unameShim() {
    return `#!/bin/sh
case "$1" in
  -s) printf '${this.hostOs}\\n' ;;
  -m) printf '${this.machine}\\n' ;;
  *) uname "$@" ;;
esac
`
  }

  bindCard(selector = SELECTOR) {
    const [deploymentId, environmentId] = selector.split('.')
    this.environmentId = selector
    const directory = path.join(this.installRoot, 'environments', selector)
    mkdirSync(directory, { recursive: true, mode: 0o700 })
    for (const privateDirectory of [this.installRoot, path.join(this.installRoot, 'environments'), directory]) {
      chmodSync(privateDirectory, 0o700)
    }
    writeText(path.join(directory, 'daemon.json'), JSON.stringify({
      studioOrigin: 'https://studio.example.com', deploymentId, environmentId, environmentName: 'test',
      studioPublicKey: 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=',
    }), 0o600)
    writeText(path.join(directory, 'daemon.token'), 'daemon-token-for-tests', 0o600)
  }

  run(args, { extraEnv = {}, stderrTTY = false } = {}) {
    mkdirSync(path.join(this.root, 'tmp'), { recursive: true, mode: 0o700 })
    const env = {
      ...process.env,
      PATH: `${this.bindir}:${process.env.PATH}`,
      HOME: this.home,
      FAKE_RELEASE_BASE: RELEASE_BASE,
      FAKE_TAG: RELEASE_TAG,
      FAKE_HTTP_DIR: this.httpDir,
      FAKE_SERVICE_STATE: this.state,
      FAKE_SERVICE_VERSION: args[0] === 'update' ? args[args.indexOf('--version') + 1] : '',
      FAKE_CARD_WORK: path.join(this.installRoot, 'environments', args[args.indexOf('--env') + 1] ?? '', '.work'),
      FAKE_SERVICE_PID: String(process.pid),
      FAKE_SERVICE_GENERATION: 'fixture-generation-1',
      DAEMON_VERIFY_TIMEOUT_SECONDS: '1',
      DAEMON_VERIFY_STABLE_SECONDS: '0',
      TMPDIR: path.join(this.root, 'tmp'),
    }
    delete env.KK_STUDIO_BIND_CODE
    Object.assign(env, extraEnv)
    if (stderrTTY) {
      // stdin is /dev/null while stderr is a real PTY, even on a noninteractive macOS runner.
      return asResult(spawnSync('python3', [PTY_RUN, SYSTEM_BASH, this.script, ...args], {
        cwd: this.root, env, encoding: 'utf8',
      }))
    }
    return asResult(spawnSync(SYSTEM_BASH, [this.script, ...args], { cwd: this.root, env, encoding: 'utf8' }))
  }

  get installRoot() {
    return path.join(this.home, '.kk-studio')
  }

  get envRoot() {
    return path.join(this.installRoot, 'environments', this.environmentId ?? SELECTOR)
  }

  get unitPath() {
    return this.hostOs === 'Linux'
      ? path.join(this.home, `.config/systemd/user/kk-cli-${this.environmentId ?? SELECTOR}.service`)
      : path.join(this.home, `Library/LaunchAgents/fun.fengwk.kkstudio.kk-cli.${this.environmentId ?? SELECTOR}.plist`)
  }
}

// A manager start normally runs a daemon that sends READY; a disconnected fixture never confirms.
const CONFIRM_INSTALL = 'if [ "$FAKE_WITHHOLD_READY" != 1 ] && [ -f "$FAKE_CARD_WORK/awaiting-ready" ]; then mv "$FAKE_CARD_WORK/awaiting-ready" "$FAKE_CARD_WORK/ready" || exit 1; fi'

const SYSTEMCTL_SHIM = String.raw`#!/bin/sh
state="$FAKE_SERVICE_STATE"
printf '%s\n' "$*" >> "$state/commands"
if [ -n "$FAKE_MANAGER_FAIL" ] && [ "$2" = "$FAKE_MANAGER_FAIL" ]; then
  echo 'injected-manager-secret' >&2
  exit 1
fi
case "$*" in
  *"reset-failed"*)
    [ "$FAKE_RESET_FAIL" = 1 ] && exit 1
    rm -f "$state/start-limit"
    exit 0 ;;
  *"show-environment"*) exit 0 ;;
  *"show --property=FragmentPath"*)
    if [ -f "$state/unit.path" ]; then cat "$state/unit.path"; fi
    exit 0
    ;;
  *"is-active --quiet"*)
    [ "$FAKE_INACTIVE" = 1 ] && exit 3
    [ -f "$state/active" ] && exit 0 || exit 3
    ;;
  *"MainPID"*) printf '%s\n' "$FAKE_SERVICE_PID"; exit 0 ;;
  *"restart"* | *"start"*)
    [ -f "$state/start-limit" ] && exit 1
    [ "$FAKE_START_FAIL" = 1 ] && exit 1
    : > "$state/active"
    if [ -f "$FAKE_CARD_WORK/managed-transaction" ]; then
      service_version=$("$FAKE_CARD_WORK/../lib/kk-cli" --version 2>/dev/null)
      service_version=\${service_version#kk-cli }
      service_version=\${FAKE_MARKER_VERSION:-$service_version}
      if [ -n "$FAKE_MUTATE_STATE_FILE" ] && [ ! -f "$state/state-mutated" ]; then
        printf 'candidate-state\\n' > "$FAKE_MUTATE_STATE_FILE"
        [ -z "$FAKE_MUTATE_TOKEN_FILE" ] || printf 'candidate-token\n' > "$FAKE_MUTATE_TOKEN_FILE"
        [ -z "$FAKE_MUTATE_WORKSPACE_FILE" ] || printf 'candidate-workspace\n' > "$FAKE_MUTATE_WORKSPACE_FILE"
        : > "$state/state-mutated"
      fi
      if [ "$FAKE_WITHHOLD_LIVE" != 1 ]; then
        printf '%s %s %s %s\n' "$service_version" "$FAKE_SERVICE_PID" "$FAKE_SERVICE_GENERATION" "$(date +%s)" > "$FAKE_CARD_WORK/managed-live"
        chmod 600 "$FAKE_CARD_WORK/managed-live"
      fi
    fi
    ${CONFIRM_INSTALL}
    exit 0
    ;;
  "--user enable "* | "--user disable "*)
    units="$HOME/.config/systemd/user"
    wants="$units/default.target.wants"
    [ -f "$units/$3" ] || exit 1
    if [ "$2" = enable ]; then
      mkdir -p "$wants" && ln -sf "$units/$3" "$wants/$3"
    else
      rm -f "$wants/$3"
    fi
    exit $?
    ;;
  *"stop"*)
    printf '%s\n' 'stop' >> "$state/events"
    rm -f "$state/active"
    exit 0
    ;;
  *"status"*)
    [ -f "$state/active" ] && exit 0 || exit 3
    ;;
  *) exit 0 ;;
esac
`

const LAUNCHCTL_SHIM = String.raw`#!/bin/sh
state="$FAKE_SERVICE_STATE"
printf '%s\\n' "$*" >> "$state/commands"
case "$1" in
  print)
    last=""
    for target in "$@"; do last="$target"; done
    case "$last" in
      gui/*/*)
        [ -f "$state/active" ] || exit 1
        printf '%s = {\n' "$last"
        if [ "$FAKE_LAUNCHD_STOPPED" != 1 ]; then
          printf '\tstate = running\n\tpid = %s\n' "$FAKE_SERVICE_PID"
        else
          printf '\tstate = not running\n\tchildren = {\n\t\tpid = %s\n\t}\n' "$FAKE_SERVICE_PID"
        fi
        printf '}\n'
        exit 0 ;;
      gui/*) exit 0 ;;
      *) exit 0 ;;
    esac
    ;;
  bootout)
    [ -f "$state/active" ] || exit 3
    rm -f "$state/active"
    exit 0
    ;;
  bootstrap)
    if [ "$FAKE_MANAGER_FAIL" = bootstrap ]; then
      echo 'injected-manager-secret' >&2
      exit 1
    fi
    : > "$state/active"
    if [ -f "$FAKE_CARD_WORK/managed-transaction" ]; then
      service_version=$("$FAKE_CARD_WORK/../lib/kk-cli" --version 2>/dev/null)
      service_version=\${service_version#kk-cli }
      service_version=\${FAKE_MARKER_VERSION:-$service_version}
      if [ -n "$FAKE_MUTATE_STATE_FILE" ] && [ ! -f "$state/state-mutated" ]; then
        printf 'candidate-state\\n' > "$FAKE_MUTATE_STATE_FILE"
        [ -z "$FAKE_MUTATE_TOKEN_FILE" ] || printf 'candidate-token\n' > "$FAKE_MUTATE_TOKEN_FILE"
        [ -z "$FAKE_MUTATE_WORKSPACE_FILE" ] || printf 'candidate-workspace\n' > "$FAKE_MUTATE_WORKSPACE_FILE"
        : > "$state/state-mutated"
      fi
      if [ "$FAKE_WITHHOLD_LIVE" != 1 ]; then
        printf '%s %s %s %s\n' "$service_version" "$FAKE_SERVICE_PID" "$FAKE_SERVICE_GENERATION" "$(date +%s)" > "$FAKE_CARD_WORK/managed-live"
        chmod 600 "$FAKE_CARD_WORK/managed-live"
      fi
    fi
    ${CONFIRM_INSTALL}
    exit 0
    ;;
  kickstart)
    [ "$2" = '-k' ] || exit 2
    exit 0
    ;;
  *) exit 0 ;;
esac
`

const PLUTIL_SHIM = String.raw`#!/bin/sh
# plutil -lint <plist>: accept well-formed enough plists, reject garbage.
if [ "$1" = "-lint" ]; then
  if head -n 1 "$2" | grep -q '^<'; then exit 0; fi
  exit 1
fi
exit 0
`

/** Run `body(tmp)` with a fresh temporary directory that is removed once `body` (sync or async) settles. */
export function withTempDir(body) {
  const directory = mkdtempSync(path.join(tmpdir(), 'kk-daemon-'))
  const cleanup = () => rmSync(directory, { recursive: true, force: true })
  let result
  try {
    result = body(directory)
  } catch (error) {
    cleanup()
    throw error
  }
  if (typeof result?.then === 'function') {
    return result.finally(cleanup)
  }
  cleanup()
  return result
}
