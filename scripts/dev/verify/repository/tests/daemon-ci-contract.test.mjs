import assert from 'node:assert/strict'
import { existsSync, readFileSync } from 'node:fs'
import test from 'node:test'
import path from 'node:path'

import { repositoryRoot } from '../../../lib/repo-root.mjs'

const root = repositoryRoot()
const daemonCi = readFileSync(path.join(root, '.github/workflows/daemon-ci.yml'), 'utf8')
const muxInterop = readFileSync(
  path.join(
    root,
    'server/platform/daemon-server/src/test/java/fun/fengwk/kkstudio/platform/daemon/transport/MuxIdeCrossLanguageTest.java',
  ),
  'utf8',
)
const release = readFileSync(path.join(root, '.github/workflows/daemon-release.yml'), 'utf8')
const docker = readFileSync(path.join(root, '.github/workflows/docker-publish.yml'), 'utf8')
const prepare = readFileSync(path.join(root, 'scripts/daemon/prepare-release.sh'), 'utf8')
const install = readFileSync(path.join(root, 'scripts/daemon/install.sh'), 'utf8')
const windowsInstall = readFileSync(path.join(root, 'scripts/daemon/install.ps1'), 'utf8')
const smoke = readFileSync(path.join(root, 'scripts/daemon/smoke-archive.sh'), 'utf8')
const themeStage = readFileSync(path.join(root, 'scripts/dev/preview/vscode-theme/build_managed.py'), 'utf8')
const themeStartupRewriter = path.join(root, 'scripts/dev/preview/vscode-theme/managed_startup.py')
const runtimeSmoke = readFileSync(path.join(root, 'scripts/daemon/smoke-runtime.mjs'), 'utf8')

test('daemon CI builds all six static targets and is reusable by Docker publishing', () => {
  assert.match(daemonCi, /workflow_call:/)
  assert.match(daemonCi, /POSTGRES_VERSION: '17'/)
  assert.match(daemonCi, /go test -count=1 -json \.\/\.\.\./)
  assert.match(daemonCi, /go test -count=1 -race \.\/\.\.\./)
  assert.doesNotMatch(daemonCi, /go test -p\s+1/)
  assert.match(daemonCi, /Install ripgrep for search parity tests[\s\S]*?if: runner\.os == 'Linux'[\s\S]*?sudo apt-get install -y ripgrep/)
  assert.match(daemonCi, /CGO_ENABLED=0 go build/)
  for (const target of ['linux/amd64', 'linux/arm64', 'darwin/amd64', 'darwin/arm64', 'windows/amd64', 'windows/arm64']) {
    assert.ok(daemonCi.includes(target), `missing cross-compile target ${target}`)
  }
  assert.match(docker, /uses: \.\/\.github\/workflows\/daemon-ci\.yml/)
})

test('Go build caches restore where they shorten the gates and never replace test execution', () => {
  // setup-go keys one cache per OS/arch and only the first job to finish saves it. Without an explicit
  // daemon/go.sum it found no dependency file and cached nothing, so every job compiled from scratch;
  // a job that finishes early must not save a partial Linux x64 cache either.
  const blocks = [daemonCi, docker, release].flatMap((workflow) =>
    [...workflow.matchAll(/uses: actions\/setup-go@[^\n]*\n((?: {8}[^\n]*\n)*)/g)].map((match) => match[1]))
  assert.ok(blocks.length >= 7)
  for (const block of blocks) {
    const cached = /^ {10}cache-dependency-path: environment\/go\.sum$/m.test(block)
    assert.notEqual(cached, /^ {10}cache: false$/m.test(block), block)
  }
  const daemonTest = daemonCi.split('\n  test:\n')[1]?.split(/\n {2}[\w-]+:\n/)[0]
  assert.match(daemonTest, /cache-dependency-path: environment\/go\.sum/)
  assert.equal(blocks.filter((block) => block.includes('cache-dependency-path')).length, 1)

  // Previously setup-go registered its post-job cache writer on every shard.
  const shard = docker.split('\n  java_shard:\n')[1]?.split(/\n {2}[\w-]+:\n/)[0]
  const goPin = shard.match(/uses: actions\/setup-go@([a-f0-9]{40})[^\n]*\n        id: shard-go\n        with:\n          go-version-file: environment\/go\.mod\n          cache: false\n/)?.[1]
  assert.ok(goPin)
  assert.ok(daemonTest.includes(`uses: actions/setup-go@${goPin}`))
  const restore = shard.split('- name: Restore the Go cache written by Daemon CI\n')[1]?.split('      - name: ')[0]
  assert.match(restore, /uses: actions\/cache\/restore@[a-f0-9]{40} /)
  assert.ok(restore.includes('path: ${{ steps.go-cache.outputs.paths }}\n'))
  assert.ok(restore.includes("key: setup-go-${{ runner.os }}-${{ steps.go-cache.outputs.arch }}-${{ steps.go-cache.outputs.image }}-go-${{ steps.shard-go.outputs.go-version }}-${{ hashFiles('environment/go.sum') }}\n"))
  assert.doesNotMatch(restore, /restore-keys:/)
  assert.match(shard, /image=\$ImageOS[\s\S]*arch=\$\(node -p 'process\.arch'\)[\s\S]*mod=\$\(go env GOMODCACHE\)[\s\S]*build=\$\(go env GOCACHE\)[\s\S]*"\$mod" "\$build"/)

  // A restored cache may hold results from an older commit; every executed go test must run again.
  const executed = [...daemonCi.matchAll(/\bgo test\b[^\n]*/g)].map(([command]) => command).filter((command) => !/ -c\b/.test(command))
  assert.equal(executed.length, 3)
  for (const command of executed) {
    assert.match(command, /^go test -count=1 /)
  }
})

test('Daemon CI checkouts do not persist runner credentials', () => {
  const checkouts = [...daemonCi.matchAll(/^      - uses: actions\/checkout@.*(?:\n(?!      - |\S).*)*/gm)]
  assert.ok(checkouts.length > 0)
  for (const [checkout] of checkouts) {
    assert.match(checkout, /\n        with:\n          persist-credentials: false(?:\n|$)/)
  }
})

test('standalone Daemon CI watches non-main branch pushes and PRs, but not tag pushes', () => {
  const push = daemonCi.split('\n  push:\n')[1]?.split('\n  pull_request:\n')[0]
  assert.match(push, /^    branches-ignore: \[main\]$/m)
  assert.doesNotMatch(push, /^    tags(?:-ignore)?:/m)
  for (const event of ['push', 'pull_request']) {
    const trigger = daemonCi.split(`\n  ${event}:\n`)[1]?.split(/\n(?: {2}\S|\S)/)[0]
    const paths = trigger?.match(/^    paths:\n((?:      - [^\n]+\n?)+)/m)?.[1].split('\n')
    assert.ok(paths, `missing paths for ${event}`)
    for (const dependency of [
      'environment/**',
      'scripts/daemon/**',
      'scripts/dev/lib/**',
      'scripts/dev/preview/vscode-theme/**',
      'client/web/src/styles.css',
      'scripts/dev/verify/reliability/**',
      'scripts/dev/verify/supply-chain/**',
      '.github/actions/**',
    ]) {
      assert.ok(paths.includes(`      - '${dependency}'`), `${event} must watch ${dependency}`)
    }
  }
})

test('Ubuntu quality runs the offline VS Code theme tests', () => {
  const quality = daemonCi.split('\n  quality:\n')[1]?.split(/\n  [\w-]+:\n/)[0]
  assert.match(quality, /runs-on: ubuntu-latest/)
  assert.match(quality, /run: python3 -B -m unittest discover -s scripts\/dev\/preview\/vscode-theme\n/)
})

test('release history scanning checks complete history and remote refs against the preceding release tag', () => {
  const history = release.split('\n  history:\n')[1]?.split(/\n  [\w-]+:\n/)[0]
  assert.match(history, /fetch-depth: 0\n\s+persist-credentials: false/)
  assert.ok(history.includes('test "$(git rev-parse --is-shallow-repository)" = false'))
  assert.ok(history.includes("git fetch --quiet origin '+refs/tags/*:refs/tags/*'"))
  assert.ok(history.includes("previous=$(git describe --tags --abbrev=0 --match 'v*' 'HEAD^')"))
  // Without an earlier tag the scan still runs, against a pinned reviewed commit.
  assert.match(history, /else\n\s+previous=[0-9a-f]{40}\n\s+fi/u)
  assert.match(history, /--remote-pr --fail-on-high --baseline "\$\{previous\}"/)
})

test('reusable Daemon CI runs the bundled IDE extension contract tests', () => {
  assert.match(daemonCi, /- name: Test IDE bridge extension\n\s+run: node --test environment\/ide-extension\/extension\.test\.cjs/)
})

test('reusable Daemon CI exercises Java and Go Mux IDE interoperability', () => {
  assert.match(daemonCi, /mux-interop:/)
  assert.match(daemonCi, /java-version: '21'/)
  assert.match(daemonCi, /CGO_ENABLED=0 go test -c \.\/internal\/transport -o/)
  assert.match(daemonCi, /IDE_MUX_TEST_PEER=[\s\S]*?MuxIdeCrossLanguageTest/)
  assert.match(muxInterop, /EnabledIfEnvironmentVariable\(named = "IDE_MUX_TEST_PEER"/)
  assert.match(muxInterop, /goUpstreamStatusHeadersAndBytesAreIndependentOfTheMuxAck/)
  assert.doesNotMatch(daemonCi, /DAEMON_BINARY/)
})

test('main CI stages release archives; release dispatch only verifies and cannot publish', () => {
  const stage = docker.split('\n  daemon_release_stage:\n')[1]?.split(/\n {2}[\w-]+:\n/)[0]
  assert.match(stage, /GO_BIN: go/)
  assert.match(stage, /scripts\/daemon\/prepare-release\.sh "\$\{tag\}"/)
  assert.match(release, /workflow_dispatch:/)
  assert.match(release, /RELEASE_ROOT: environment\/release/)
  assert.match(release, /github\.event_name == 'push' && startsWith\(github\.ref, 'refs\/tags\/'\)/)
  assert.doesNotMatch(release, /^ {2}(quality|test):/m)
})

test('release staging builds the Daemon executable and packages updater-compatible runtime layout', () => {
  assert.match(prepare, /GOOS="\$goos" GOARCH="\$arch" CGO_ENABLED=0/)
  assert.match(prepare, /-trimpath/)
  assert.match(prepare, /-ldflags/)
  assert.match(prepare, /kk-cli\.exe/)
  assert.match(prepare, /\.\/cmd\/kk-cli/)
  assert.match(prepare, /kk-cli \$version/)
  assert.match(prepare, /runtime\/code-server/)
  assert.match(prepare, /ide-extension/)
  assert.match(prepare, /\.sha256/)
})

test('Unix and Windows installers check the bound card, start kk-cli and use the card run lock', () => {
  assert.match(install, /kk-cli daemon check/)
  assert.match(install, /install-lock hold/)
  assert.match(install, /install-lock wait/)
  // The service runs the card launcher, which repairs an interrupted update before starting kk-cli.
  assert.match(install, /local arguments=\("\$INSTALL_LAUNCHER" "\$ENV_ROOT" "\$ENV_ID"\)/)
  assert.match(install, /exec "\$LIB\/kk-cli" daemon start "\$ENV_ID" --runtime-dir "\$LIB"/)
  assert.match(install, /SERVICE_PREFIX=kk-cli/)
  assert.doesNotMatch(install, /--check-config|--config-file|--token-file/)
  assert.match(windowsInstall, /kk-cli\.exe/)
  assert.match(windowsInstall, /daemon", "check"/)
  assert.match(windowsInstall, /"install-lock", "hold"/)
  assert.match(windowsInstall, /"install-lock", "wait"/)
  assert.match(windowsInstall, /kk-cli-\$\(\$script:CurrentSid\)/)
  assert.doesNotMatch(windowsInstall, /__lock-helper|--check-config/)
})

test('archive smoke verifies the Daemon executable and bundled IDE runtime', () => {
  assert.match(smoke, /kk-cli/)
  assert.ok(smoke.includes(String.raw`^kk-cli\ [0-9A-Za-z._+-]+$`))
  assert.match(smoke, /runtime\/code-server\/out\/node\/entry\.js/)
  assert.match(smoke, /ide-extension\/extension\.cjs/)
  assert.match(smoke, /--version/)
})

test('managed theme stage and archive consumer use only native theme assets', () => {
  assert.match(prepare, /build_managed\.py[\s\S]*?--staged-runtime/)
  assert.match(themeStage, /THEME_PATH = DEFAULT_THEMES \/ "themes\/kk-studio-dark\.json"/)
  assert.match(themeStage, /"stagedFiles"/)
  assert.doesNotMatch(themeStage, /WORKBENCH_MANAGED_STARTUP_STYLE|server-main\.js|workbench\.html|workbench\.js/)
  assert.equal(existsSync(themeStartupRewriter), false)
  assert.match(runtimeSmoke, /KK Studio Dark/)
  assert.match(runtimeSmoke, /native managed code-server theme content ok/)
  assert.doesNotMatch(runtimeSmoke, /WORKBENCH_MANAGED_STARTUP_STYLE|managed runtime marker/)
  assert.match(smoke, /smoke-runtime\.mjs/)
})

test('daemon quality runs pinned deadcode for every supported OS family', () => {
  const command = 'run: node scripts/dev/verify/repository/deadcode.mjs'
  const validate = workflow => assert.ok(workflow.includes(command))
  validate(daemonCi)
  assert.throws(() => validate(daemonCi.replace(command, 'run: true')))
  const script = readFileSync(path.join(root, 'scripts/dev/verify/repository/deadcode.mjs'), 'utf8')
  assert.match(script, /golang.org\/x\/tools\/cmd\/deadcode@v0\.52\.0/u)
  assert.match(script, /\['linux', 'darwin', 'windows'\]/u)
})
