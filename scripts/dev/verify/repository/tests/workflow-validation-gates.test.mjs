import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { globSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { SHARD_COUNT } from '../../../ci/wait-java-shards.mjs'
import { repositoryRoot } from '../../../lib/repo-root.mjs'

const root = repositoryRoot()
const daemonCi = readFileSync(`${root}/.github/workflows/daemon-ci.yml`, 'utf8')
const release = readFileSync(`${root}/.github/workflows/daemon-release.yml`, 'utf8')
const docker = readFileSync(`${root}/.github/workflows/docker-publish.yml`, 'utf8')
const dockerJob = (id) => docker.split(`\n  ${id}:\n`)[1]?.split(/\n  [\w-]+:\n/)[0]
const daemonJob = (id) => daemonCi.split(`\n  ${id}:\n`)[1]?.split(/\n  [\w-]+:\n/)[0]

test('repository script tests include launchers and every script and mock test, but daemon CI stays scoped', () => {
  const action = readFileSync(`${root}/.github/actions/repository-script-tests/action.yml`, 'utf8')
  const local = 'bash scripts/dev/ci/test-scripts.sh'
  const command = `${local} "$TEST_GLOBS"`
  assert.match(action, /globs:\n[^\n]+\n    required: false/)
  assert.match(action, /TEST_GLOBS: \$\{\{ inputs\.globs \}\}/)
  assert.ok(action.includes(`run: ${command}\n`))
  assert.doesNotMatch(dockerJob('repository_tests'), /globs:/)
  const selected = (entry, globs = '') => {
    // Capture the actual Node arguments without recursively running this test.
    const result = spawnSync('bash', ['-c', `node() { printf '%s\\n' "$@"; }; export -f node; ${entry}`], {
      cwd: root, encoding: 'utf8', env: { ...process.env, TEST_GLOBS: globs },
    })
    assert.equal(result.status, 0, result.stderr)
    const [flag, ...files] = result.stdout.trim().split('\n')
    assert.equal(flag, '--test')
    return files.sort()
  }
  const all = selected(local)
  assert.deepEqual(selected(command), all)
  assert.ok(all.includes('scripts/dev/tests/app-contracts.test.mjs'))
  assert.deepEqual(all, globSync(['scripts/**/*.test.mjs', 'deploy/test/mock/**/*.test.mjs'], {
    cwd: root, exclude: ['**/node_modules/**'],
  }).sort())
  const subset = daemonJob('quality').match(/globs: (.+)/)[1]
  assert.deepEqual(selected(command, subset), globSync(subset.split(' '), { cwd: root }).sort())
})

test('Java jobs fall back to the newest Maven repository cache when any pom.xml changes', () => {
  // setup-java's own cache only hits the exact hash of every pom.xml, so each version bump started all Java jobs
  // with an empty repository at once and Maven Central answered with 429.
  const key = "key: setup-java-${{ runner.os }}-x64-maven-${{ hashFiles('**/pom.xml') }}\n"
  const fallback = 'restore-keys: setup-java-${{ runner.os }}-x64-maven-\n'
  // The protobuf fixture runs real Maven but must not publish its partial repository as the reactor cache.
  const scripts = dockerJob('repository_tests').split('uses: ./.github/actions/repository-script-tests')[0]
  assert.match(scripts, /uses: actions\/cache\/restore@/u)
  assert.ok(scripts.includes('path: ~/.m2/repository\n') && scripts.includes(key) && scripts.includes(fallback))
  assert.doesNotMatch(scripts, /uses: actions\/cache(?:\/save)?@/u)
  for (const [name, workflow] of [['docker-publish', docker], ['daemon-ci', daemonCi]]) {
    assert.doesNotMatch(workflow, /cache: maven/u, name)
    const javaJobs = workflow.split(/\n {2}(?=[\w-]+:\n)/u).filter((job) => job.includes('actions/setup-java@'))
    assert.ok(javaJobs.length > 0, name)
    for (const job of javaJobs) {
      assert.ok(job.includes('path: ~/.m2/repository\n') && job.includes(key) && job.includes(fallback), `${name} ${job.split('\n')[0]}`)
    }
  }
})

test('daemon CI is reusable and compiles all six supported static targets', () => {
  assert.match(daemonCi, /workflow_call:/)
  assert.match(daemonCi, /CGO_ENABLED=0 go build/)
  for (const target of ['linux/amd64', 'linux/arm64', 'darwin/amd64', 'darwin/arm64', 'windows/amd64', 'windows/arm64']) {
    assert.ok(daemonCi.includes(target), `missing target ${target}`)
  }
})

test('daemon Mux interop runs Java↔Go and TypeScript↔Go while preserving IDE interop coverage', () => {
  const muxJob = daemonCi.split('\n  mux-interop:\n')[1]?.split('\n  test:\n')[0]
  assert.ok(muxJob)
  assert.match(muxJob, /actions\/setup-node@[^\n]+\n\s+with:\n\s+node-version:/)
  assert.match(muxJob, /run: npm --prefix client\/web ci\n/)
  assert.match(muxJob, /run: scripts\/dev\/verify\/mux-interop\.sh\n/)
  assert.match(muxJob, /run: \|[\s\S]*CGO_ENABLED=0 go test -c \.\/internal\/transport[\s\S]*MuxIdeCrossLanguageTest/)

  const triggerPaths = (event, next) => daemonCi.split(`\n  ${event}:\n`)[1]?.split(`\n  ${next}:\n`)[0]
  const expectedPaths = [
    'scripts/dev/verify/mux-interop.sh',
    'scripts/dev/verify/production-interop.sh',
    'server/**',
    'client/web/src/platform/app-events/**',
    'client/web/src/features/environment/ide/**',
    'client/web/src/platform/mux/**',
    'client/web/package.json',
    'client/web/package-lock.json',
    'client/web/vite.config.ts',
    'client/web/vite.recover-empty-plugin.ts',
    'client/web/src/test-setup.ts',
  ]
  for (const [event, next] of [['push', 'pull_request'], ['pull_request', 'permissions']]) {
    const paths = triggerPaths(event, next)
    assert.ok(paths, `missing ${event} paths`)
    for (const pattern of expectedPaths) {
      assert.ok(paths.includes(`'${pattern}'`), `${event} is missing ${pattern}`)
    }
  }
})

test('Docker runs Daemon CI; a tag release requires its successful same-commit main publish', () => {
  assert.match(docker, /uses: \.\/\.github\/workflows\/daemon-ci\.yml/)
  assert.match(docker, /^  publish:\n    name: build and push image\n/m)
  assert.doesNotMatch(docker, /^ {2}(quality|test):/m)
  assert.doesNotMatch(release, /^ {2}(daemon_ci|quality|test|stage|smoke_archives):|uses: .*daemon-ci\.yml/m)
  assert.match(release, /^  verify:\n    name: verify daemon release\n    runs-on: ubuntu-latest\n    permissions:\n      contents: read\n      actions: read\n/m)
  // Both events check the same main commit: only its main push run built and smoked the archives.
  assert.match(release, /- name: Require successful main Docker publish\n        id: validated\n        env:\n          GH_TOKEN: \$\{\{ github\.token \}\}\n          RELEASE_COMMIT: \$\{\{ steps\.tag\.outputs\.commit \}\}/)
  // Only branch, event and commit go to the server: GitHub serves its status filter from an index that can keep a
  // finished run as in_progress, which made the dry run for an already validated commit fail.
  assert.match(release, /actions\/workflows\/docker-publish\.yml\/runs' \\\n\s+-f branch=main -f event=push -f head_sha="\$\{RELEASE_COMMIT\}" \\\n\s+--jq '\.workflow_runs\[\] \| select\(\.status == "completed" and \.conclusion == "success"\)/)
  assert.doesNotMatch(release, /-f status=/)
  assert.match(release, /actions\/runs\/\$\{run\}\/jobs" \\\n\s+--jq '\.jobs\[\] \| select\(\.name == "build and push image" and \.conclusion == "success"\)/)
  assert.ok(release.indexOf('Require successful main Docker publish') < release.indexOf('Download the verified release archives'))
  assert.doesNotMatch(release, /name: Check documentation layout|name: Run repository script tests/)
})

test('release preflight rejects missing publish proof and API errors', () => {
  const gate = release.match(/- name: Require successful main Docker publish\n[\s\S]*?        run: \|\n((?: {10}[^\n]*\n)+)/)?.[1]
  assert.ok(gate)
  const commit = '1'.repeat(40)
  // The runs endpoint applies the step's own --jq filter to the commit's main push runs. The unfinished run 30
  // and the failed run 40 come first and list a publish job, so only the run-level status check keeps them out;
  // of the successful runs only the second attempt endpoint of run 20 yields a successful publish job.
  const runs = JSON.stringify({
    workflow_runs: [
      { id: 30, run_attempt: 1, status: 'in_progress', conclusion: null },
      { id: 40, run_attempt: 1, status: 'completed', conclusion: 'failure' },
      { id: 10, run_attempt: 2, status: 'completed', conclusion: 'success' },
      { id: 20, run_attempt: 1, status: 'completed', conclusion: 'success' },
    ],
  })
  const gh = `gh() {
    local filter='' previous=''
    for arg in "$@"; do
      if [[ "$previous" == --jq ]]; then filter=$arg; fi
      previous=$arg
    done
    case "$*" in
      *docker-publish.yml/runs*)
        case "$scenario" in
          api-error) return 1 ;;
          no-run) jq -r "$filter" <<<'{"workflow_runs":[]}' ;;
          *) jq -r "$filter" <<<"$runs" ;;
        esac ;;
      *actions/runs/10/attempts/2/jobs*) return 0 ;;
      *actions/runs/20/attempts/1/jobs*)
        if [[ "$scenario" == success ]]; then echo 100; fi ;;
      *actions/runs/30/attempts/1/jobs* | *actions/runs/40/attempts/1/jobs*) echo 999 ;;
      *) return 1 ;;
    esac
  }`
  const dir = mkdtempSync(path.join(tmpdir(), 'kk-studio-release-gate-'))
  try {
    for (const scenario of ['success', 'no-run', 'no-publish', 'api-error']) {
      const GITHUB_OUTPUT = path.join(dir, `${scenario}.output`)
      writeFileSync(GITHUB_OUTPUT, '')
      const result = spawnSync('bash', ['-c', `${gh}\n${gate}`], {
        encoding: 'utf8', env: { ...process.env, RELEASE_COMMIT: commit, scenario, GITHUB_OUTPUT, runs },
      })
      assert.equal(result.status, scenario === 'success' ? 0 : 1, `${scenario}: ${result.stderr}`)
      assert.ok((scenario === 'success' ? result.stdout : result.stderr).includes(commit), scenario)
      // The archives are downloaded from exactly the run whose publish job proved this commit.
      assert.equal(readFileSync(GITHUB_OUTPUT, 'utf8'), scenario === 'success' ? 'run_id=20\n' : '', scenario)
    }
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('release creates only after a complete lookup confirms the tag is absent', () => {
  // The old release view branch treated every query failure as absence and called create.
  const publish = release.split('- name: Publish GitHub Release\n')[1]?.split('        run: |\n')[1]
  assert.ok(publish)
  const RELEASE_TAG = 'v1.2.3'
  const RELEASE_PLATFORMS = 'linux-amd64'
  const files = ['LICENSE', 'THIRD_PARTY_NOTICES', ...['.tar.gz', '.tar.gz.sha256', '.json']
    .map((suffix) => `kk-cli-${RELEASE_TAG}-${RELEASE_PLATFORMS}${suffix}`)]
  const content = 'staged asset'
  const digest = `sha256:${createHash('sha256').update(content).digest('hex')}`
  const assets = files.map((name) => ({ name, digest }))
  const RELEASE_ROOT = mkdtempSync(path.join(tmpdir(), 'kk-release-publish-'))
  const gh = `gh() {
    case "$*" in
      'api --paginate repos/{owner}/{repo}/releases?per_page=100')
        printf '%s\\n' "$page1"
        if [[ -n "$error" ]]; then
          echo "$error" >&2
          return 1
        fi
        printf '%s\\n' "$page2" ;;
      'release view '*) echo "$error" >&2; return 1 ;;
      'release create '*|'release edit '*|'release upload '*) printf '%s\\n' "$1 $2" ;;
      *) echo "unexpected gh command: $*" >&2; return 2 ;;
    esac
  }`
  try {
    const platform = path.join(RELEASE_ROOT, RELEASE_PLATFORMS)
    mkdirSync(platform)
    for (const file of files) writeFileSync(path.join(platform, file), content)
    for (const error of ['gh: Forbidden (HTTP 403)', 'gh: Not Found (HTTP 404)', 'gh: HTTP 502', 'connection reset']) {
      const result = spawnSync('bash', ['-c', `${gh}\n${publish}`], {
        encoding: 'utf8', env: { ...process.env, RELEASE_ROOT, RELEASE_TAG, RELEASE_PLATFORMS, page1: '[]', error },
      })
      assert.equal(result.status, 1)
      assert.equal(result.stderr, `${error}\n`)
      assert.equal(result.stdout, '')
    }
    for (const [matches, expected] of [
      [[], 'release create\nrelease edit\n'],
      [[{ tag_name: RELEASE_TAG, draft: true, assets: assets.slice(0, 1) }], 'release upload\nrelease edit\n'],
      [[{ tag_name: RELEASE_TAG, draft: false, assets }], 'published release already has the staged assets\n'],
    ]) {
      const result = spawnSync('bash', ['-c', `${gh}\n${publish}`], {
        encoding: 'utf8', env: {
          ...process.env, RELEASE_ROOT, RELEASE_TAG, RELEASE_PLATFORMS,
          page1: '[{"tag_name":"v1.2.2"}]', page2: JSON.stringify(matches), error: '',
        },
      })
      assert.equal(result.status, 0, result.stderr)
      assert.equal(result.stdout, expected)
    }
  } finally {
    rmSync(RELEASE_ROOT, { recursive: true, force: true })
  }
})

test('Java integration tests build their own daemon with the configured Go toolchain', () => {
  const shard = dockerJob('java_shard')
  assert.match(shard, /uses: actions\/setup-go@/)
  assert.match(shard, /go-version-file: environment\/go\.mod/)
  assert.match(shard, /mvn -f server\/pom\.xml -B -ntp test "-Dsurefire\.excludesFile=\$excludes"/)
})

test('Docker pull requests reuse Java and Web gates without entering the publish path', () => {
  const [nonPublish, publish] = docker.split('\n  publish:\n')
  // Pin the PR trigger and job boundaries without running Maven or publishing anything.
  assert.match(nonPublish, /^  pull_request:\n    branches:\n      - main\n      - dev\n(?=  \w+:)/m)
  assert.doesNotMatch(nonPublish, /^  pull_request_target:/m)
  assert.match(nonPublish, /^permissions:\n  contents: read\n\n/m)
  assert.doesNotMatch(nonPublish, /\bsecrets\s*(?:\.|\[|:\s*inherit\b)|docker\/(?:login|build-push)-action@/)
  assert.doesNotMatch(nonPublish, /uses: actions\/checkout@[^\n]+\n(?!        with:\n          persist-credentials: false\n)/)

  const validate = dockerJob('validate')
  for (const id of ['validate', 'java_shard', 'validate_frontend', 'frontend_coverage', 'frontend_browser']) {
    assert.match(dockerJob(id), /^    if: github\.event_name == 'pull_request' \|\| github\.ref_name == 'main' \|\| \(github\.event_name == 'workflow_dispatch' && inputs\.validate_only\)$/m, id)
  }
  assert.match(validate, /path: runtime\/cache\/ide-static\n\s+key: ide-static-\$\{\{ hashFiles\('environment\/runtime-manifest\.json', 'scripts\/dev\/lib\/stage-ide-static\.mjs'\) \}\}/)
  assert.match(validate, /scripts\/dev\/package-distribution\.sh --all-modules/)
  assert.match(validate, /jacoco:merge@merge-studio-coverage jacoco:check@check-studio-merged-coverage/)
  assert.match(validate, /-Dtest=WebApplicationStartupSubprocessTest/)
  assert.match(validate, /name: Stage the verified distribution artifact\n        if: github\.event_name != 'pull_request'\n/)
  assert.match(validate, /name: Upload the verified distribution artifact\n        if: github\.event_name != 'pull_request'\n        uses: actions\/upload-artifact@/)
  assert.match(publish, /if: >-\n      \$\{\{\n        always\(\)\n        && !cancelled\(\)\n        && \(github\.event_name == 'push' \|\| github\.event_name == 'workflow_dispatch'\)\n/)
})

test('full validation runs the two-server matrix on this run’s verified JAR and Linux Daemon before publishing', () => {
  const job = dockerJob('distributed_e2e')
  assert.match(job, /^    if: github\.ref_name == 'main' \|\| \(github\.event_name == 'workflow_dispatch' && inputs\.validate_only\)$/m)
  assert.match(job, /^    needs: \[validate, daemon_ci\]$/m)
  assert.match(job, /npm ci\s+npx --no-install playwright install --with-deps chromium/)
  assert.doesNotMatch(job, /run-id:|continue-on-error:|--real|--only|--with-branch/)
  for (const name of ['kk-studio-app', 'daemon-release']) {
    assert.ok(job.includes(`name: ${name}-\${{ github.sha }}`))
  }
  assert.ok(job.includes('JAVA_HOME="${JAVA_HOME_21_X64:?}" bash scripts/dev/ci/distributed-e2e.sh "$RUNNER_TEMP/verified-app" "$RUNNER_TEMP/daemon-release/linux-amd64"'))
  const publish = dockerJob('publish')
  assert.match(publish, /^      - distributed_e2e$/m)
  assert.match(publish, /github\.ref_name == 'main'[\s\S]*needs\.distributed_e2e\.result == 'success'[\s\S]*github\.ref_name != 'main'[\s\S]*needs\.distributed_e2e\.result == 'skipped'/)
})

test('parallel Java gates merge all shards before handing the smoke-tested JAR to publish', () => {
  // Keep the scheduling and failure gates explicit: publishing never races test or coverage completion.
  const shard = dockerJob('java_shard')
  const validate = dockerJob('validate')
  const publish = dockerJob('publish')
  for (const id of ['java_shard', 'validate', 'frontend_coverage', 'daemon_ci']) {
    assert.doesNotMatch(dockerJob(id), /^    needs:/m)
  }
  for (const id of ['repository_tests', 'validate_frontend', 'frontend_browser']) {
    assert.match(dockerJob(id), /^    needs: preflight$/m)
  }
  for (const id of ['repository_tests', 'frontend_coverage']) {
    assert.ok(publish.includes(`needs.${id}.result == 'success'`))
    assert.ok(publish.includes(`needs.${id}.result == 'skipped'`))
  }
  assert.match(dockerJob('repository_tests'), /uses: \.\/\.github\/actions\/repository-script-tests/)
  assert.ok(shard.includes(`name: java shard \${{ matrix.shard }}/${SHARD_COUNT}\n`))
  assert.ok(shard.includes(`shard: [${Array.from({ length: SHARD_COUNT }, (_, i) => i + 1).join(', ')}]\n`))
  assert.match(shard, /name: java-shard-\$\{\{ matrix\.shard \}\}/)
  // The root server/pom.xml pins the artifact root, so module paths survive when a shard only hits one directory;
  // a shard without any execution data fails before upload instead of passing an empty artifact along.
  assert.match(shard, /path: \|\n\s+server\/pom\.xml\n\s+server\/\*\*\/target\/jacoco\.exec\n/)
  assert.match(shard, /find server -path '\*\/target\/jacoco\.exec' -size \+0c \| grep -q \./)
  assert.match(shard, /name: java-surefire-shard-\$\{\{ matrix\.shard \}\}-attempt-\$\{\{ github\.run_attempt \}\}/)
  assert.match(shard, /-Dspotless\.check\.skip=true -Dcheckstyle\.skip=true -Djacoco\.haltOnFailure=false/)
  assert.match(validate, /permissions:\n      actions: read\n      contents: read/)
  assert.match(validate, /-Dtest=WebApplicationStartupSubprocessTest[^\n]*\n[^\n]*-Djacoco\.skip=true/)
  assert.match(validate, /wait-java-shards\.mjs[\s\S]*pattern: java-shard-\*[\s\S]*merge-java-coverage\.mjs[\s\S]*jacoco:check@check-merged-line-coverage[\s\S]*jacoco:check@check-studio-merged-coverage[\s\S]*Upload the verified distribution artifact/)
  assert.doesNotMatch(validate, /jacoco:check@[^\n]*-Djacoco\.haltOnFailure=false/)
  assert.match(publish, /name: build and push image/)
  assert.match(publish, /needs:\n      - preflight\n      - repository_tests\n      - frontend_coverage\n      - validate\n      - java_shard\n      - validate_frontend\n      - frontend_browser\n      - daemon_ci/)
  assert.match(publish, /github\.ref_name == 'main'[\s\S]*needs\.java_shard\.result == 'success'[\s\S]*github\.ref_name != 'main'[\s\S]*needs\.java_shard\.result == 'skipped'/)
})

test('Java shards overlap media installation with compilation and gate tests on the install status', () => {
  const shard = dockerJob('java_shard')
  assert.match(shard, /Set up PostgreSQL client tools[\s\S]*Start installing storage media tools[\s\S]*mvn -f server\/pom\.xml -B -ntp process-test-classes[\s\S]*Wait for storage media tools[\s\S]*Build and check the storage media probe[\s\S]*\$GITHUB_PATH[\s\S]*mvn -f server\/pom\.xml -B -ntp test /)
  const skipFlags = '-Dspotless.check.skip=true -Dcheckstyle.skip=true -Djacoco.haltOnFailure=false'
  assert.match(shard, new RegExp(`process-test-classes [^\\n]*\\n +${skipFlags.replaceAll('.', '\\.')}`))

  // Separate Bash invocations model Actions steps; sudo is stubbed so this never runs apt.
  const script = (name) => shard.split(`- name: ${name}\n`)[1]?.match(/run: \|\n((?: {10}[^\n]*\n)+)/)?.[1]
  const start = script('Start installing storage media tools')
  const wait = script('Wait for storage media tools')
  assert.ok(start && wait)
  const installThenWait = (fakeApt) => {
    const RUNNER_TEMP = mkdtempSync(path.join(tmpdir(), 'kk-studio-media-install-'))
    try {
      const env = { ...process.env, RUNNER_TEMP, DEBS: RUNNER_TEMP, STORAGE_MEDIA_PACKAGES: 'ffmpeg pkg-config' }
      const options = { encoding: 'utf8', env, timeout: 5000 }
      const launched = spawnSync('bash', ['-c', `sudo() { echo 'fake apt log'; ${fakeApt}; }\n${start}`], options)
      assert.equal(launched.status, 0, launched.stderr)
      assert.equal(launched.stdout, '')
      return spawnSync('bash', ['-c', wait], options)
    } finally {
      rmSync(RUNNER_TEMP, { recursive: true, force: true })
    }
  }
  for (const code of [0, 23]) {
    const waited = installThenWait(`return ${code}`)
    assert.equal(waited.status, code, waited.stderr)
    assert.equal(waited.stderr, code === 0 ? '' : 'fake apt log\n')
    // A successful install still shows its apt log and duration, so a slow download, lock wait or
    // package setup is visible in the job log instead of only as a long wait.
    if (code === 0) {
      assert.match(waited.stdout, /^::group::Storage media install log \(\d+ s\)\nfake apt log\n::endgroup::\n$/)
    }
  }

  // A slow apt mirror only delays the shard, so the wait follows a live installer to its status without a limit of
  // its own. The former fixed 600 s limit failed a healthy shard whose mirror ran at 35 kB/s, and an installer that
  // died without a status stayed undetected until that limit expired (beyond this test's 5 s timeout).
  const slow = installThenWait('sleep 1; return 0')
  assert.equal(slow.status, 0, slow.stderr)
  const killed = installThenWait('kill -KILL "$BASHPID"')
  assert.equal(killed.status, 1, killed.stderr)
  assert.equal(killed.stderr, 'Storage media installer exited without a status\nfake apt log\n')
})

test('apt package files come from a cache keyed by the exact files apt resolves', () => {
  // Ubuntu mirrors have served the 67 MB media set at ~50 kB/s (21 minutes on one Azure runner), so a
  // cached package set is restored before each install, and apt reads and fills that directory.
  const shard = dockerJob('java_shard')
  assert.match(shard, /env:\n      STORAGE_MEDIA_PACKAGES: ffmpeg libheif-dev zlib1g-dev pkg-config\n/)
  assert.match(shard, /Set up PostgreSQL client tools[\s\S]*- name: Restore storage media packages\n {8}id: media-debs\n(?: {8}#[^\n]*\n)? {8}uses: \.\/\.github\/actions\/apt-package-cache\n {8}with:\n {10}name: storage-media-debs\n {10}packages: \$\{\{ env\.STORAGE_MEDIA_PACKAGES \}\}\n {6}- name: Start installing storage media tools\n/)
  assert.match(shard, /DEBS: \$\{\{ steps\.media-debs\.outputs\.archives \}\}[\s\S]*sudo apt-get install --yes --no-install-recommends -o Dir::Cache::Archives="\$DEBS" "\$\{packages\[@\]\}"/)
  // The Linux archive smoke installs its native broker host libraries the same way, after a fresh index.
  const smoke = daemonJob('test')
  assert.match(smoke, /- name: Update the Ubuntu package index\n[^\n]*\n        run: sudo apt-get update\n      - name: Restore native broker host library packages\n        id: broker-debs\n[^\n]*\n        uses: \.\/\.github\/actions\/apt-package-cache\n        with:\n          name: native-broker-debs\n          packages: \$\{\{ env\.NATIVE_BROKER_PACKAGES \}\}\n/)
  assert.match(smoke, /DEBS: \$\{\{ steps\.broker-debs\.outputs\.archives \}\}[\s\S]*sudo apt-get install --yes --no-install-recommends -o Dir::Cache::Archives="\$DEBS" "\$\{packages\[@\]\}"/)

  const action = readFileSync(`${root}/.github/actions/apt-package-cache/action.yml`, 'utf8')
  assert.match(action, /uses: actions\/cache@[0-9a-f]{40} # v4\n {6}with:\n {8}path: \$\{\{ steps\.resolve\.outputs\.archives \}\}\/\*\.deb\n {8}key: \$\{\{ steps\.resolve\.outputs\.key \}\}\n/)
  // The key covers file name, size and digest only, so the serving mirror never splits the cache while
  // any package version change does.
  const resolve = action.match(/run: \|\n((?: {8}[^\n]*\n)+)/)?.[1]
  assert.ok(resolve)
  const keyFor = (listing) => {
    const dir = mkdtempSync(path.join(tmpdir(), 'kk-studio-media-key-'))
    try {
      const GITHUB_OUTPUT = path.join(dir, 'output')
      const fakeApt = `apt-get() { printf '%s\\n' ${listing.map((line) => `"${line}"`).join(' ')}; }\n`
      const env = { ...process.env, GITHUB_OUTPUT, RUNNER_TEMP: dir, NAME: 'storage-media-debs', PACKAGES: 'ffmpeg pkg-config' }
      const result = spawnSync('bash', ['-c', fakeApt + resolve], { encoding: 'utf8', env })
      assert.equal(result.status, 0, result.stderr)
      const output = readFileSync(GITHUB_OUTPUT, 'utf8')
      assert.ok(output.startsWith(`archives=${path.join(dir, 'storage-media-debs')}\n`), output)
      return output.match(/\nkey=(storage-media-debs-[0-9a-f]{16})\n$/)?.[1]
    } finally {
      rmSync(dir, { recursive: true, force: true })
    }
  }
  const file = (host, version) => `'http://${host}/ubuntu/pool/universe/f/ffmpeg/ffmpeg_${version}_amd64.deb' ffmpeg_${version}_amd64.deb 1938 SHA256:${version === '8.0.1' ? 'aa' : 'bb'}`
  const azure = keyFor([file('azure.archive.ubuntu.com', '8.0.1')])
  assert.ok(azure)
  assert.equal(keyFor([file('archive.ubuntu.com', '8.0.1')]), azure)
  assert.notEqual(keyFor([file('azure.archive.ubuntu.com', '8.0.2')]), azure)
})

test('jobs that use apt switch the regional EC2 Ubuntu archive to the Azure archive first', () => {
  // Hosted runners on AWS list us-west-2.ec2.archive.ubuntu.com first; it served apt at ~35 kB/s, so a
  // 67 MB install took over 30 minutes. Runners on Azure list azure.archive.ubuntu.com and stay unchanged,
  // as does the arm64 ports archive.
  const action = readFileSync(`${root}/.github/actions/ubuntu-mirror/action.yml`, 'utf8')
  const run = action.match(/run: \|\n((?: {8}[^\n]*\n)+)/)?.[1]
  assert.ok(run)
  const list = (first) => [first, 'https://archive.ubuntu.com/ubuntu/', 'https://security.ubuntu.com/ubuntu/']
    .map((uri, index) => `${uri}\tpriority:${index + 1}\n`).join('')
  const azure = list('http://azure.archive.ubuntu.com/ubuntu/')
  const ports = 'http://us-west-2.ec2.ports.ubuntu.com/ubuntu-ports/\tpriority:1\n'
  for (const [before, after] of [[list('http://us-west-2.ec2.archive.ubuntu.com/ubuntu/'), azure], [azure, azure], [ports, ports]]) {
    const dir = mkdtempSync(path.join(tmpdir(), 'kk-studio-ubuntu-mirror-'))
    try {
      const mirrors = path.join(dir, 'apt-mirrors.txt')
      writeFileSync(mirrors, before)
      // The sudo stub edits the temporary list in place of /etc/apt/apt-mirrors.txt.
      const stub = 'sudo() { "${@:1:$#-1}" "$MIRRORS"; }\n'
      const result = spawnSync('bash', ['-c', stub + run], { encoding: 'utf8', env: { ...process.env, MIRRORS: mirrors } })
      assert.equal(result.status, 0, result.stderr)
      assert.equal(readFileSync(mirrors, 'utf8'), after)
    } finally {
      rmSync(dir, { recursive: true, force: true })
    }
  }

  const jobs = (workflow) => {
    const body = workflow.split('\njobs:\n')[1]
    const starts = [...body.matchAll(/^  ([\w-]+):\n/gm)]
    return starts.map((match, index) => [match[1], body.slice(match.index, starts[index + 1]?.index)])
  }
  const checked = []
  for (const [name, workflow] of [['docker-publish', docker], ['daemon-ci', daemonCi], ['daemon-release', release]]) {
    for (const [id, job] of jobs(workflow)) {
      const firstApt = job.search(/uses: \.\/\.github\/actions\/(?:postgres-client|protoc)|apt-get |playwright install --with-deps/)
      if (firstApt === -1) continue
      const mirror = job.indexOf('uses: ./.github/actions/ubuntu-mirror')
      assert.ok(mirror !== -1 && mirror < firstApt, `${name} ${id}`)
      checked.push(`${name} ${id}`)
    }
  }
  assert.deepEqual(checked, [
    'docker-publish repository_tests', 'docker-publish java_shard', 'docker-publish validate', 'docker-publish validate_frontend', 'docker-publish frontend_browser', 'docker-publish distributed_e2e',
    'daemon-ci quality', 'daemon-ci mux-interop', 'daemon-ci test',
  ])
})

test('the frontend quality gate checks browser protobuf output with the Daemon compiler', () => {
  const check = 'scripts/dev/verify/generated-contracts/control-proto.sh --check'
  const compiler = 'uses: ./.github/actions/protoc'
  assert.ok(daemonCi.includes(compiler))
  const quality = dockerJob('validate_frontend')
  assert.match(quality, /npm --prefix client\/web ci[\s\S]*uses: \.\/\.github\/actions\/protoc/)
  assert.ok(quality.indexOf(`run: ${check}`) > quality.indexOf(compiler))
})

test('the frontend quality gate and both Playwright shards run independently with separate diagnostics', () => {
  const quality = dockerJob('validate_frontend')
  const browser = dockerJob('frontend_browser')
  // Build already runs the production typecheck; coverage runs the full Vitest suite.
  const { scripts } = JSON.parse(readFileSync(`${root}/client/web/package.json`, 'utf8'))
  assert.ok(scripts.build.split(' && ').includes(scripts.typecheck))
  assert.equal(scripts.typecheck, 'tsc -b')
  assert.equal(scripts['typecheck:test'], 'tsc -p tsconfig.test.json')
  assert.equal(scripts.lint, 'eslint .')
  assert.equal(scripts.coverage, 'vitest run --coverage')
  assert.match(scripts['test:browser'], /&& playwright test$/)
  for (const script of ['lint', 'typecheck:test', 'build']) {
    assert.ok(quality.includes(`run: npm --prefix client/web run ${script}\n`), script)
  }
  assert.doesNotMatch(quality, /test:browser|playwright install/)
  const coverage = dockerJob('frontend_coverage')
  assert.match(coverage, /npm --prefix client\/web ci[\s\S]*npm --prefix client\/web run coverage/)
  assert.match(coverage, /path: client\/web\/coverage\//)
  assert.match(browser, /fail-fast: false\n      matrix:\n        shard: \[1, 2\]/)
  assert.match(browser, /npm --prefix client\/web ci[\s\S]*playwright install --with-deps chromium[\s\S]*npm --prefix client\/web run test:browser -- --shard=\$\{\{ matrix\.shard \}\}\/2\n/)
  assert.match(browser, /Upload frontend browser diagnostics\n        if: \$\{\{ always\(\) \}\}/)
  assert.match(browser, /name: frontend-browser-\$\{\{ matrix\.shard \}\}\$\{\{ job\.status == 'failure' && format\('-attempt-\{0\}', github\.run_attempt\) \|\| '' \}\}/)
})

test('main CI stages and smokes the Daemon release; the tag release verifies and publishes that artifact', () => {
  // The tag run publishes the archives that main already built and smoked for the same commit.
  const stage = daemonJob('release_stage')
  const smoke = daemonJob('test')
  assert.match(stage, /^    name: stage daemon release\n    if: github\.ref_name == 'main' \|\| github\.event_name == 'workflow_dispatch'\n/)
  assert.match(stage, /RELEASE_TAG="\$\{tag\}" node scripts\/dev\/verify\/repository\/check-version-alignment\.mjs/)
  assert.match(stage, /prepare-release\.sh [^\n]* &&\n\s+cd [^\n]* &&\n\s+sha256sum --check/)
  assert.match(stage, /wait "\$\{pid\}" \|\| failed=1\n\s+done\n\s+if \[ "\$\{failed\}" -ne 0 \]; then\n\s+exit 1\n\s+fi\n\s+echo "tag=\$\{tag\}" >> "\$\{GITHUB_OUTPUT\}"/)
  assert.match(stage, /name: daemon-release-\$\{\{ github\.sha \}\}\n\s+path: environment\/release\n/)
  // One runner per platform tests the sources and then smokes the archive, even when the tests failed.
  assert.match(smoke, /^    needs: release_stage\n    if: \$\{\{ !cancelled\(\) && \(needs\.release_stage\.result == 'success' \|\| needs\.release_stage\.result == 'skipped'\) \}\}\n/)
  assert.match(smoke, /- name: Smoke-test this host archive\n        if: \$\{\{ !cancelled\(\) && needs\.release_stage\.result == 'success' \}\}\n/)
  assert.doesNotMatch(docker, /smoke-archive|prepare-release/)
  assert.match(smoke, /name: daemon-release-\$\{\{ github\.sha \}\}\n\s+path: environment\/release\n/)
  // Staging, smoke and the release cover the same platforms.
  const platforms = (text) => text.match(/RELEASE_PLATFORMS: ([^\n]+)\n/)?.[1].split(' ').sort()
  assert.deepEqual(platforms(stage), platforms(release))
  assert.deepEqual([...smoke.matchAll(/platform: ([a-z]+-[a-z0-9]+)\n/g)].map(([, platform]) => platform).sort(), platforms(release))

  assert.match(release, /workflow_dispatch:/)
  assert.match(release, /git merge-base --is-ancestor "\$\{commit\}" refs\/remotes\/origin\/main/)
  assert.match(release, /node scripts\/dev\/verify\/repository\/check-version-alignment\.mjs/)
  for (const [commit, runId] of [['steps.tag.outputs.commit', 'steps.validated.outputs.run_id'], ['needs.verify.outputs.commit', 'needs.verify.outputs.run_id']]) {
    assert.ok(release.includes(`name: daemon-release-\${{ ${commit} }}\n          path: \${{ env.RELEASE_ROOT }}\n          run-id: \${{ ${runId} }}\n          github-token: \${{ github.token }}\n`), commit)
  }
  assert.match(release, /- name: Check the downloaded archive digests\n[\s\S]*- name: Publish GitHub Release\n/)
})

test('release publishes only on tag push after both independent read-only gates succeed', () => {
  const job = (id) => release.split(`\n  ${id}:\n`)[1]?.split(/\n  [\w-]+:\n/)[0]
  const history = job('history')
  const verify = job('verify')
  for (const gate of [history, verify]) {
    assert.doesNotMatch(gate, /^    (needs|if):|^\s+continue-on-error:/m)
  }
  assert.match(history, /^    permissions:\n      contents: read\n    steps:/m)
  assert.doesNotMatch(history, /actions\/download-artifact@/)
  assert.match(verify, /actions\/download-artifact@/)
  assert.doesNotMatch(verify, /check-sensitive-history\.mjs/)

  const publish = job('publish')
  // The event-only condition retains Actions' implicit success() check on both dependencies.
  assert.match(publish, /^    if: \$\{\{ github\.event_name == 'push' && startsWith\(github\.ref, 'refs\/tags\/'\) \}\}\n    needs: \[history, verify\]\n/m)
  assert.match(publish, /^    permissions:\n      contents: write\n      actions: read\n/m)
  assert.equal([...release.matchAll(/^\s+contents: write$/gm)].length, 1)
})

test('push and PR workflows retain npm audit and unused-client gates', () => {
  for (const command of [
    'run: bash scripts/dev/verify/supply-chain/audit.sh npm',
    'run: npm --prefix client/web run lint:unused',
    'run: node --test client/web/scripts/tests/*.test.mjs',
  ]) {
    const validate = workflow => assert.ok(workflow.includes(command))
    validate(docker)
    assert.throws(() => validate(docker.replace(command, 'run: true')))
  }
  assert.match(dockerJob('npm_audit'), /node-version: \$\{\{ env\.NODE_VERSION \}\}/u)
})


test('npm audit gates publishing on every branch independently of heavy gates', () => {
  const audit = dockerJob('npm_audit')
  assert.match(audit, /name: npm dependency audit\n    needs: preflight/u)
  assert.doesNotMatch(audit, /^    if:/mu)
  const publish = dockerJob('publish')
  const needs = publish.split('    #')[0]
  assert.match(needs, /^      - npm_audit$/mu)
  const condition = publish.split('    if: >-\n')[1].split('    runs-on:')[0]
  assert.match(condition.split("github.ref_name == 'main'")[0], /needs\.npm_audit\.result == 'success'/u)
  assert.doesNotMatch(condition, /needs\.npm_audit\.result == 'skipped'/u)
})

const interop = readFileSync(`${root}/scripts/dev/verify/production-interop.sh`, 'utf8')
const interopLines = interop.replaceAll('\\\n', ' ').split('\n')

function interopTests(command) {
  const variable = command.match(/-Dtest="\$(\w+)"/u)[1]
  return interopLines.find(line => line.startsWith(`${variable}=`)).split("'")[1]
}

test('production interop exercises managed language servers through both real execution paths', () => {
  assert.match(interop, /^export KK_LOCALAGENT_PRODUCTION_TEST=1$/mu)
  const command = interopLines.find(line => line.startsWith('mvn '))
  assert.match(interopTests(command), /(?:^|,)EnvironmentExecProcessIntegrationTest#shellQueriesTheManagedLanguageServer,EnvironmentExecProcessIntegrationTest#managedComparisonPinsLiveFilesWithoutChangingEitherBranch,LocalTurnProductionChainTest,/u)
})

test('production execution runs the gated bridge EOF regression with the real Node runtime', () => {
  const command = interopLines.find(line => line.startsWith('mvn '))
  assert.ok(interopTests(command).split(',').includes('LocalTurnFixtureTest'))
})

test('production IDE runs real lease expiry alongside the main chain in separate JVMs', () => {
  const command = interopLines.find(line => line.startsWith('mvn ') && line.includes('-Dkk-studio.it.ide.code-server-release='))
  const args = command.split(/\s+/u)
  const tests = interopTests(command).split(',')
  assert.ok(tests.includes('IdeLeaseExpiryAcceptanceTest'))
  assert.ok(tests.includes('IdeRecoveryControlChainTest'))
  assert.ok(tests.includes('IdeProductionChainAcceptanceTest'))
  assert.ok(tests.includes('IdeSharedDocumentsProductionChainAcceptanceTest'))
  assert.ok(tests.includes('ChatSpaceCollaborationAcceptanceTest'))
  assert.ok(tests.includes('ChatSpaceDeploymentIsolationAcceptanceTest'))
  assert.ok(tests.includes('ChatSpaceScheduleConflictAcceptanceTest'))
  assert.ok(args.includes('-Dkk-studio.it.ide.studio-ui=true'))
  assert.ok(args.includes('-Dkk-studio.it.ide.lease-expiry=true'))
  assert.ok(args.includes('-DforkCount=2'))
  assert.ok(args.includes('-Dsurefire.runOrder=alphabetical'))
})

test('both production Maven groups verify their own selectors and fresh report suffix', () => {
  const commands = interopLines.filter(line => line.startsWith('mvn '))
  assert.equal(commands.length, 2)
  assert.match(interop, /^report_id=.*uuid\.uuid4\(\)/mu)
  for (const [index, group] of ['execution', 'ide'].entries()) {
    const command = commands[index]
    assert.ok(command.includes('-pl web -am test '))
    assert.ok(command.includes('-Dsurefire.failIfNoSpecifiedTests=false'))
    assert.ok(command.includes(`-Dtest="$${group}_tests"`))
    assert.ok(command.includes(`-Dsurefire.reportNameSuffix="$report_id-${group}"`))
    assert.equal(interopLines[interopLines.indexOf(command) + 1], `check_reports "$report_id-${group}" "$${group}_tests"`)
  }
})

test('production interop requires successful Surefire cases for every selected class and method', () => {
  const check = interop.match(/^check_reports\(\) \{[\s\S]*?^\}$/mu)[0]
  const dir = mkdtempSync(path.join(tmpdir(), 'interop-reports-'))
  const report = (module, name, method, { suffix = 'current', status = '' } = {}) => {
    const reports = path.join(dir, 'server', module, 'target/surefire-reports')
    mkdirSync(reports, { recursive: true })
    const suite = `example.${name}(${suffix})`
    const problem = status ? `<${status}>private-output</${status}>` : ''
    const item = method ? `<testcase classname="${suite}" name="${method}">${problem}</testcase>` : ''
    writeFileSync(path.join(reports, `TEST-example.${name}-${suffix}.xml`),
      `<testsuite name="${suite}" tests="${method ? 1 : 0}" errors="${Number(status === 'error')}"
          failures="${Number(status === 'failure')}" skipped="${Number(status === 'skipped')}">
        ${item}<system-out>private-output</system-out>
      </testsuite>`)
  }
  const verify = (scenario, expected = 1) => {
    const result = spawnSync('bash', ['-c', `${check}\ncheck_reports current 'PeerTest,WebTest#query'`], {
      cwd: dir, encoding: 'utf8',
    })
    assert.equal(result.status, expected, `${scenario}: ${result.stderr}`)
    assert.doesNotMatch(result.stdout + result.stderr, /private-output/u)
    if (expected === 0) assert.equal(result.stdout, 'PeerTest: 1 passed\nWebTest#query: 1 passed\n')
  }
  try {
    report('platform/daemon-server', 'PeerTest', 'connect')
    verify('missing class')
    report('web', 'WebTest', 'query', { suffix: 'old' })
    verify('stale report')
    report('platform/runtime', 'WebTest', 'query')
    verify('unrelated module')
    writeFileSync(path.join(dir, 'server/web/target/surefire-reports/TEST-example.WebTest-current.xml'), '<private-output>')
    verify('malformed XML')
    report('web', 'WebTest', '')
    verify('empty suite')
    report('web', 'WebTest', 'queryOther(Path)')
    verify('wrong method')
    for (const status of ['skipped', 'error', 'failure']) {
      report('web', 'WebTest', 'query(Path)', { status })
      verify(status)
    }
    report('web', 'WebTest', 'query(Path)')
    verify('success', 0)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('production IDE stages the SPA after test resources and retains failed-run diagnostics', () => {
  const script = readFileSync(`${root}/scripts/dev/verify/production-interop.sh`, 'utf8')
  assert.ok(script.includes('-Dkk-studio.it.ide.studio-dist="$work/spa"'))
  const pom = readFileSync(`${root}/server/web/pom.xml`, 'utf8')
  assert.match(pom, /<exclude>static\/\*\*<\/exclude>/u)
  assert.ok(pom.includes('<directory>${kk-studio.it.ide.studio-dist}</directory>'))
  assert.ok(script.includes('--outDir "$work/spa"'))
  assert.ok(script.indexOf('cmp "$work/spa/index.html" server/web/target/test-classes/static/index.html') >
    script.indexOf('-Dkk-studio.it.ide.studio-dist='))
  const job = daemonCi.split('\n  production-interop:\n')[1]?.split('\n  test:\n')[0]
  assert.match(job, /if: failure\(\)[\s\S]*uses: actions\/upload-artifact@/u)
  for (const directory of ['kk-ide-records-', 'ide-cross-node-records-', 'r4-ide-owner-handoff-records-']) {
    assert.ok(job.includes(`/tmp/${directory}*/`))
  }
})
