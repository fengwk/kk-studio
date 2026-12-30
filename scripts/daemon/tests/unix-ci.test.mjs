import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../dev/lib/repo-root.mjs'
import { writeTarGz } from './support/tar.mjs'

const ROOT = repositoryRoot()
const workflow = (name) => readFileSync(path.join(ROOT, '.github/workflows', name), 'utf8')

function jobBlock(text, name) {
  const match = new RegExp(`^  ${name}:\\n([\\s\\S]*?)(?=^  [A-Za-z_][A-Za-z_0-9]*:|$(?![\\s\\S]))`, 'm').exec(text)
  assert.ok(match, `missing job: ${name}`)
  return match[1]
}

function releaseStep(job, step) {
  const block = jobBlock(workflow('daemon-release.yml'), job).split(`      - name: ${step}\n`)[1]
  const body = block?.match(/^        run: \|\n((?:^ {10}[^\n]*\n|^\n)+)/m)?.[1]
  assert.ok(body, `missing shell body: ${step}`)
  return body.replace(/^ {10}/gm, '')
}

test('release tag gate accepts the installer version alphabet and length limit', () => {
  const script = releaseStep('verify', 'Require a safe release tag on a main commit')
  const tag = `v1.2.3+${'a'.repeat(58)}`
  // Isolate tag validation from the separate Git ancestry gate.
  const run = (value) => spawnSync('bash', ['-c', `git() { echo fixture; }\n${script}`], {
    encoding: 'utf8',
    env: { ...process.env, RELEASE_TAG: value, GITHUB_EVENT_NAME: 'push', GITHUB_OUTPUT: '/dev/null' },
  })
  const accepted = run(tag)
  assert.equal(accepted.status, 0, accepted.stderr)
  for (const invalid of [`${tag}a`, 'v1/2', 'v']) {
    const rejected = run(invalid)
    assert.equal(rejected.status, 1)
    assert.match(rejected.stderr, /unsupported release tag/)
  }
})

test('Unix installer help distinguishes the Linux journal from macOS log files', () => {
  const result = spawnSync('bash', [path.join(ROOT, 'scripts/daemon/install.sh'), 'help'], { encoding: 'utf8' })
  assert.equal(result.status, 0, result.stderr)
  assert.match(result.stdout, /Service logs on Linux: journalctl --user -u kk-cli-<selector>\.service/)
  assert.match(result.stdout, /Service logs on macOS: daemon\.stdout\.log and daemon\.stderr\.log in the environment directory/)
})

test('release reruns verify GitHub digests before making any writes', { skip: process.platform !== 'linux' }, (t) => {
  const script = releaseStep('publish', 'Publish GitHub Release')
  const stage = mkdtempSync(path.join(tmpdir(), 'kk-release-publish-'))
  t.after(() => rmSync(stage, { recursive: true, force: true }))
  const platform = 'linux-amd64'
  const tag = 'v1.3.1+test'
  const stem = `kk-cli-${tag}-${platform}`
  const names = ['LICENSE', 'THIRD_PARTY_NOTICES', `${stem}.tar.gz`, `${stem}.tar.gz.sha256`, `${stem}.json`]
  mkdirSync(path.join(stage, platform))
  const assets = names.map((name) => {
    writeFileSync(path.join(stage, platform, name), name)
    return { name, digest: `sha256:${createHash('sha256').update(name).digest('hex')}` }
  })
  const [first, ...rest] = assets
  // Stub only gh; execute the YAML shell with real files, jq, and sha256sum. No remote call is possible.
  // The release list is served as two pages so the tag lookup must read every page.
  const gh = `exec 3>&1
  gh() {
    if [ "$*" = "api --paginate repos/{owner}/{repo}/releases?per_page=100" ]; then
      echo view >&3
      [ -n "$FIXTURE_LIST_FAILS" ] && return 1
      printf '%s\\n' "$FIXTURE_PAGE_1" "$FIXTURE_PAGE_2"
    else
      printf '%s\\n' "$*" >&3
    fi
  }
  `
  const other = { tag_name: 'v0.0.1', draft: false, assets: [] }
  const run = (isDraft, remoteAssets, { listFails = false } = {}) => spawnSync('bash', ['-c', `${gh}${script}`], {
    encoding: 'utf8',
    env: {
      ...process.env, RELEASE_TAG: tag, RELEASE_ROOT: stage, RELEASE_PLATFORMS: platform,
      FIXTURE_PAGE_1: JSON.stringify([other]),
      FIXTURE_PAGE_2: JSON.stringify(remoteAssets ? [{ tag_name: tag, draft: isDraft, assets: remoteAssets }] : []),
      FIXTURE_LIST_FAILS: listFails ? '1' : '',
    },
  })

  // Only a complete list without the tag creates the release.
  const absent = run(false, null)
  assert.equal(absent.status, 0, absent.stderr)
  assert.match(absent.stdout, new RegExp(`^view\\nrelease create ${tag.replace(/[.+]/g, '\\$&')} --draft`))

  // The former `gh release view` treated any query error as "absent" and created a release.
  const failedQuery = run(false, assets, { listFails: true })
  assert.notEqual(failedQuery.status, 0)
  assert.equal(failedQuery.stdout, 'view\n')
  const published = run(false, assets)
  assert.equal(published.status, 0, published.stderr)
  assert.equal(published.stdout, 'view\npublished release already has the staged assets\n')

  const draft = run(true, rest)
  assert.equal(draft.status, 0, draft.stderr)
  assert.equal(draft.stdout, `view\nrelease upload ${tag} ${path.join(stage, platform, first.name)}\nrelease edit ${tag} --draft=false\n`)

  for (const [isDraft, remoteAssets, diagnostic] of [
    [false, rest, /missing asset LICENSE/],
    [true, [...rest, { ...first, name: 'extra' }], /outside the staged set/],
    [false, [{ name: first.name }, ...rest], /missing or mismatched digest/],
    [true, [{ ...rest[0], digest: first.digest }, ...rest.slice(1)], /missing or mismatched digest/],
    [false, [...assets, first], /duplicated/],
  ]) {
    const rejected = run(isDraft, remoteAssets)
    assert.equal(rejected.status, 1, rejected.stderr)
    assert.match(rejected.stderr, diagnostic)
    assert.equal(rejected.stdout, 'view\n')
  }
})

test('daemon CI owns the release script suite and is reusable', () => {
  const ci = workflow('daemon-ci.yml')
  assert.match(ci, /^  workflow_call:/m)
  const quality = jobBlock(ci, 'quality')
  assert.ok(quality.includes('actions/setup-node'))
  assert.ok(quality.includes('actions/setup-go'))
  assert.ok(quality.includes('Run repository script tests'))
  assert.ok(quality.includes('GO_BIN: go'))
  assert.ok(quality.includes('scripts/daemon/tests/*.test.mjs'))
  assert.ok(quality.includes('scripts/dev/verify/reliability/tests/daemon-entrypoint-contracts.test.mjs'))
  assert.ok(quality.includes('scripts/dev/verify/supply-chain/tests/supply-chain.test.mjs'))
})

test('main CI stages the release with the configured Go and smokes every host including Windows', () => {
  const ci = workflow('daemon-ci.yml')
  const stage = jobBlock(ci, 'release_stage')
  assert.ok(stage.includes('actions/setup-go'))
  assert.ok(stage.includes('GO_BIN: go'))
  assert.ok(stage.includes('scripts/daemon/prepare-release.sh'))
  const smoke = jobBlock(ci, 'test')
  assert.ok(smoke.includes('windows-latest'))
  assert.ok(smoke.includes('smoke-archive.ps1'))
  const cross = smoke.split('      - name: Download staged archives')[0]
  assert.match(cross, /if: matrix\.platform == 'macos-arm64' && needs\.release_stage\.result == 'success'/)
  assert.ok(cross.includes('scripts/daemon/prepare-release.sh "$RELEASE_TAG" linux arm64'))
  assert.ok(cross.includes('mv environment/release/linux-arm64 "$probe/"'))
  assert.ok(cross.includes('for target in ./kk-cli ./runtime/code-server/lib/node; do'))
  // The tag workflow publishes those verified archives; it neither rebuilds nor re-smokes them.
  const release = workflow('daemon-release.yml')
  assert.doesNotMatch(release, /prepare-release\.sh "|smoke-archive\.(?:sh|ps1) "|uses: actions\/setup-go/)
})

test('Windows archive parity requires a real pass, not a skipped or missing test', (t) => {
  const smoke = jobBlock(workflow('daemon-ci.yml'), 'test').split('      - name: Smoke-test this host archive')[1]
  const script = smoke.match(/^        run: \|\n([\s\S]*?esac)$/m)?.[1]
  assert.ok(script)
  const cwd = mkdtempSync(path.join(tmpdir(), 'kk-windows-search-'))
  t.after(() => rmSync(cwd, { recursive: true, force: true }))
  const dir = path.join(cwd, 'environment/release/windows-amd64')
  mkdirSync(dir, { recursive: true })
  writeTarGz(path.join(dir, 'kk-cli-fixture-windows-amd64.tar.gz'), [{
    name: './runtime/code-server/lib/vscode/node_modules/@vscode/ripgrep-universal/bin/win32-x64/rg.exe',
    content: 'packaged',
  }])
  const fixture = `
    powershell() { :; }
    go() {
      test "$(cat "\${PATH%%:*}/rg.exe")" = packaged || return 2
      test "$*" = '-C environment test -count=1 -v -run ^TestGrepMatchesRipgrep$ ./internal/coding/search' || return 3
      echo "$RESULT"
    }`
  const run = result => spawnSync('bash', ['-c', `${fixture}\n${script}`], {
    cwd, encoding: 'utf8', env: { ...process.env, PLATFORM: 'windows-amd64', RELEASE_TAG: 'fixture', RESULT: result },
  })
  const passed = run('--- PASS: TestGrepMatchesRipgrep (0.05s)')
  assert.equal(passed.status, 0, passed.stderr)
  for (const result of ['--- SKIP: TestGrepMatchesRipgrep (0.00s)', 'PASS', '--- PASS: TestGrepMatchesRipgrepOther (0.00s)']) {
    assert.notEqual(run(result).status, 0)
  }
})

test('release verification accepts only the archives staged for this tag and commit', (t) => {
  const script = releaseStep('verify', 'Verify the release archives')
  const root = mkdtempSync(path.join(tmpdir(), 'kk-release-verify-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const platform = 'linux-amd64'
  const tag = 'v1.3.1'
  const commit = 'a'.repeat(40)
  const stem = `kk-cli-${tag}-${platform}`
  const dir = path.join(root, platform)
  mkdirSync(dir)
  // The archives now come from the main run of the tagged commit instead of this workflow, so each
  // download must prove it was staged for exactly this tag and commit and is byte-identical to its digest.
  const verifyWith = ({ archive = 'archive', metadataTag = tag, metadataCommit = commit } = {}) => {
    writeFileSync(path.join(dir, `${stem}.tar.gz`), archive)
    const digest = createHash('sha256').update('archive').digest('hex')
    writeFileSync(path.join(dir, `${stem}.tar.gz.sha256`), `${digest}  ${stem}.tar.gz\n`)
    writeFileSync(path.join(dir, `${stem}.json`), JSON.stringify({
      tag: metadataTag, commit: metadataCommit, artifact: `${stem}.tar.gz`, artifactSha256: digest,
    }))
    return spawnSync('bash', ['-c', script], {
      encoding: 'utf8',
      env: { ...process.env, RELEASE_TAG: tag, RELEASE_COMMIT: commit, RELEASE_ROOT: root, RELEASE_PLATFORMS: platform },
    })
  }
  const accepted = verifyWith()
  assert.equal(accepted.status, 0, accepted.stderr)
  for (const [variant, diagnostic] of [
    [{ metadataCommit: 'b'.repeat(40) }, /metadata does not match v1\.3\.1 at a{40}/],
    [{ metadataTag: 'v1.3.0' }, /metadata does not match/],
    [{ archive: 'tampered' }, /FAILED/],
  ]) {
    const rejected = verifyWith(variant)
    assert.equal(rejected.status, 1, JSON.stringify(variant))
    assert.match(rejected.stdout + rejected.stderr, diagnostic)
  }
})

test('Docker publishing waits for reusable Daemon CI before publishing', () => {
  const docker = workflow('docker-publish.yml')
  assert.ok(jobBlock(docker, 'daemon_ci').includes('./.github/workflows/daemon-ci.yml'))
  const publish = jobBlock(docker, 'publish')
  const needs = publish.split('needs:\n')[1].split('    if:')[0]
  for (const name of ['preflight', 'validate', 'validate_frontend', 'daemon_ci']) {
    assert.ok(needs.includes(`      - ${name}\n`), name)
    assert.ok(publish.includes(`needs.${name}.result == 'success'`), name)
  }
})
