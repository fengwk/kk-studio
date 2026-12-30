import assert from 'node:assert/strict'
import { execFileSync, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, copyFileSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { stage } from '../../../ci/app-artifact.mjs'
import { REPO_ROOT } from '../../../lib/repo-root.mjs'
import { ALL_CASES, caseEnabled, parseArgs } from '../run-matrix.mjs'

const version = '2.4.1'
const artifact = `kk-cli-v${version}-linux-amd64.tar.gz`
const args = parseArgs(['--distributed', '--base-url-b', 'http://127.0.0.1:18083'])
const selected = ALL_CASES.filter(c => caseEnabled(c, args))
const distributed = selected.filter(c => c.requires.has('distributed')).map(c => c.id)
const regular = selected.find(c => !c.requires.has('distributed')).id

// Only Docker and the live stack are replaced. Exercise real Git, JAR/manifest, tar and digest checks.
function fixture(t) {
  const root = mkdtempSync(path.join(tmpdir(), 'distributed-artifacts-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const repo = path.join(root, 'repo')
  const app = path.join(root, 'verified-app')
  const daemon = path.join(root, 'linux-amd64')
  const archive = path.join(daemon, artifact)
  const metadata = archive.replace(/\.tar\.gz$/, '.json')
  const temp = path.join(root, 'runner temp')
  const calls = path.join(root, 'calls')
  const ci = path.join(repo, 'scripts/dev/ci')
  const e2e = path.join(repo, 'scripts/dev/verify/e2e')
  for (const dir of [ci, e2e, temp, daemon, path.join(repo, 'server'),
    path.join(root, 'BOOT-INF/classes/static/assets'), path.join(root, 'dist/runtime/code-server/lib')]) {
    mkdirSync(dir, { recursive: true })
  }
  for (const file of ['app-artifact.mjs', 'distributed-e2e.sh']) {
    copyFileSync(path.join(REPO_ROOT, 'scripts/dev/ci', file), path.join(ci, file))
  }
  writeFileSync(path.join(repo, 'server/pom.xml'), `<project><artifactId>kk-studio-parent</artifactId>\n<version>${version}</version></project>`)
  copyFileSync(path.join(REPO_ROOT, 'scripts/dev/verify/e2e/run.sh'), path.join(e2e, 'run.sh'))
  writeFileSync(path.join(e2e, 'lib.sh'), `
REPO_ROOT=$PWD
DAEMON_ENV_NAME=fixture
step() { echo "$*"; }
die() { exit 1; }
`)
  writeFileSync(path.join(e2e, 'distributed.sh'), `#!/usr/bin/env bash
set -eu
echo "stack $* $DISTRIBUTED_PROJECT_NAME $DISTRIBUTED_APP_IMAGE $DISTRIBUTED_DAEMON_IMAGE" >> "$CALLS"
echo private-runner-output >&2
if [[ $MODE == startup ]]; then exit 1; fi
`, { mode: 0o755 })
  writeFileSync(path.join(e2e, 'run-matrix.mjs'), `
import { appendFileSync, copyFileSync, mkdirSync } from 'node:fs'
export const { ALL_CASES, parseArgs, caseEnabled } = await import(process.env.MATRIX)
if (process.argv[1].endsWith('run-matrix.mjs')) {
  appendFileSync(process.env.CALLS, 'matrix ' + process.argv.slice(2).join(' ') + '\\n')
  const latest = process.env.E2E_REPORT_ROOT + '/latest'
  mkdirSync(latest, { recursive: true })
  copyFileSync(process.env.SUMMARY, latest + '/summary.json')
  if (process.env.MODE === 'fail') process.exitCode = 1
}
`)
  writeFileSync(path.join(root, 'docker'), `#!/usr/bin/env bash
set -eu
echo "$*" >> "$CALLS"
echo private-docker-output >&2
case "$1 $2" in
  'image ls') if [[ $MODE == collision ]]; then echo occupied; fi ;;
  'buildx build')
    if [[ $* == *daemon.Dockerfile* ]]; then
      if [[ $MODE == partial ]]; then exit 1; fi
      for arg in "$@"; do
        if [[ $arg == builder=* ]]; then test -x "\${arg#builder=}/distribution/kk-cli"; exit; fi
      done
      exit 1
    fi ;;
  'image inspect') if [[ $MODE == stale ]]; then echo stale; else echo "$GITHUB_SHA"; fi ;;
  'image rm') : ;;
  *) exit 99 ;;
esac
`, { mode: 0o755 })
  const git = (...args) => execFileSync('git', args, { cwd: repo, encoding: 'utf8' }).trim()
  git('init', '-q')
  git('add', '.')
  git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', '-c', 'commit.gpgsign=false', 'commit', '-qm', 'fixture')
  const commit = git('rev-parse', 'HEAD')
  writeFileSync(path.join(root, 'BOOT-INF/classes/static/index.html'), '<div></div>')
  writeFileSync(path.join(root, 'BOOT-INF/classes/static/assets/app.js'), 'export {}')
  const jar = path.join(root, 'fixture.jar')
  execFileSync('zip', ['-qr', jar, 'BOOT-INF'], { cwd: root })
  stage({ jar, output: app, version, sourceCommit: commit })
  for (const file of ['kk-cli', 'runtime/code-server/lib/node']) {
    writeFileSync(path.join(root, 'dist', file), '#!/bin/sh\nexit 0\n', { mode: 0o755 })
  }
  execFileSync('tar', ['-czf', archive, '-C', path.join(root, 'dist'), '.'])
  const artifactSha256 = createHash('sha256').update(readFileSync(archive)).digest('hex')
  writeFileSync(`${archive}.sha256`, `${artifactSha256}  ${artifact}\n`)
  const manifest = { tag: `v${version}`, commit, projectVersion: version, os: 'linux', arch: 'amd64', entrypoint: 'kk-cli', artifact, artifactSha256 }
  writeFileSync(metadata, JSON.stringify(manifest))

  function run(mode = '', sha = commit) {
    writeFileSync(calls, '')
    const summary = path.join(root, 'summary.json')
    const results = selected.map(({ id }) => ({ id, status: 'pass' }))
    const target = mode.startsWith('regular-') ? regular : distributed[0]
    const index = results.findIndex(r => r.id === target)
    if (mode.endsWith('skip')) results[index].status = 'skip'
    if (mode === 'fail') results[index].status = 'fail'
    if (mode.endsWith('missing')) results.splice(index, 1)
    writeFileSync(summary, JSON.stringify({ results, error: 'private-summary-output' }))
    const result = spawnSync('bash', [path.join(ci, 'distributed-e2e.sh'), app, daemon], {
      cwd: root, encoding: 'utf8', env: {
        HOME: root, PATH: `${root}${path.delimiter}${process.env.PATH}`, GITHUB_SHA: sha,
        RUNNER_TEMP: temp, CALLS: calls, MODE: mode, SUMMARY: summary,
        MATRIX: new URL('../run-matrix.mjs', import.meta.url).href,
      },
    })
    assert.doesNotMatch(result.stdout + result.stderr, /private-/)
    assert.deepEqual(readdirSync(temp), [])
    const commands = readFileSync(calls, 'utf8').split('\n').filter(Boolean)
    return { ...result, commands }
  }
  return { repo, app, archive, metadata, manifest, commit, run }
}

test('the replaceable builder supplies only the distribution, not the integrity-checked npm CLI', () => {
  const file = readFileSync(path.join(REPO_ROOT, 'deploy/reliability/daemon.Dockerfile'), 'utf8')
  const [builder, npm] = file.split('FROM ${NODE_IMAGE} AS npm-cli')
  assert.match(builder, /scripts\/daemon\/prepare-release\.sh/)
  assert.match(npm, /npm pack .*sha512sum -c SHA512SUMS.*FROM debian:bookworm-slim/s)
  assert.match(npm, /COPY --from=npm-cli --chown=root:root \/npm-payload /)
  assert.deepEqual(file.match(/^COPY --from=builder .*$/gm), [
    'COPY --from=builder --chown=kkdaemon:kkdaemon /distribution /opt/kk-studio/daemon',
  ])
})

test('rejects the wrong checkout, mismatched release metadata and damaged artifacts before Docker', t => {
  const { repo, app, archive, metadata, manifest, run } = fixture(t)
  const reject = result => {
    assert.equal(result.status, 1)
    assert.deepEqual(result.commands, [])
  }
  reject(run('', 'a'.repeat(40)))
  const dirty = path.join(repo, 'untracked')
  writeFileSync(dirty, '')
  reject(run())
  rmSync(dirty)
  for (const patch of [{ commit: 'b'.repeat(40) }, { arch: 'arm64' }, { tag: 'v0' },
    { artifact: 'other.tar.gz' }, { artifactSha256: '0'.repeat(64) }]) {
    writeFileSync(metadata, JSON.stringify({ ...manifest, ...patch }))
    reject(run())
  }
  writeFileSync(metadata, JSON.stringify(manifest))
  appendFileSync(archive, 'broken')
  const corrupt = run()
  reject(corrupt)
  assert.match(corrupt.stderr, /daemon checksum mismatch/)
  appendFileSync(path.join(app, 'app.jar'), 'broken')
  const damaged = run()
  reject(damaged)
  assert.match(damaged.stderr, /application verification failed/)
})

test('builds from matching artifacts, runs the unfiltered matrix and removes only its own tags', t => {
  const { run, commit, app } = fixture(t)
  const result = run()
  assert.equal(result.status, 0, result.stderr)
  assert.equal(args.frontendUrl, '')
  assert.ok(selected.length > distributed.length && distributed.length >= 10)
  assert.equal(result.stdout.trim(), `total=${selected.length} pass=${selected.length} fail=0 skip=0 distributed=${distributed.length}/${distributed.length}`)
  const builds = result.commands.filter(line => line.startsWith('buildx build '))
  assert.equal(builds.length, 2)
  const [, , flag, project, appImage, daemonImage] = result.commands.find(line => line.startsWith('stack up ')).split(' ')
  assert.equal(flag, '--skip-build')
  assert.equal(result.commands.find(line => line.startsWith('matrix ')),
    'matrix --base-url http://127.0.0.1:18082 --daemon-env fixture --distributed --base-url-b http://127.0.0.1:18083')
  assert.deepEqual(result.commands.filter(line => line.startsWith('image inspect ')).map(line => line.split(' ').at(-1)),
    [appImage, daemonImage])
  assert.match(project, /^kk-distributed-[a-f0-9-]+$/)
  assert.notEqual(appImage, daemonImage)
  assert.ok(builds[0].endsWith(`--file deploy/local/Dockerfile --target verified-artifact --build-context heif-probe-src=deploy/local/media ${app}`))
  assert.match(builds[1], /--file deploy\/reliability\/daemon.Dockerfile --build-context builder=.*\/builder \.$/)
  for (const [index, image] of [appImage, daemonImage].entries()) {
    assert.ok(builds[index].includes(`--label org.opencontainers.image.revision=${commit} --tag ${image} `))
    assert.ok(result.commands.includes(`image ls -q --filter reference=${image}`))
  }
  assert.deepEqual(result.commands.filter(line => line.startsWith('image rm ')),
    [appImage, daemonImage].map(image => `image rm --no-prune ${image}`))
})

test('never replaces an existing image or falls back to source, and cleans up partial builds', t => {
  const { run } = fixture(t)
  for (const [mode, count, diagnostic] of [
    ['collision', 0, /already exists/], ['partial', 1, /build failed/],
    ['stale', 2, /preflight failed/], ['startup', 2, /startup/],
  ]) {
    const { status, commands, stderr } = run(mode)
    assert.match(stderr, diagnostic)
    assert.equal(status, 1, mode)
    assert.equal(commands.filter(line => line.startsWith('image rm ')).length, count, mode)
    assert.equal(commands.some(line => line.startsWith('stack ')), mode === 'startup')
    assert.ok(!commands.some(line => line.startsWith('build ')))
    if (mode === 'collision') assert.ok(!commands.some(line => line.startsWith('buildx ')))
  }
})

test('requires every selected case to pass without printing raw results', t => {
  const { run } = fixture(t)
  for (const mode of ['missing', 'skip', 'fail', 'regular-missing', 'regular-skip']) {
    const result = run(mode)
    assert.equal(result.status, 1)
    assert.match(result.stderr, /report failed validation/)
    const isRegular = mode.startsWith('regular-')
    const passed = isRegular ? distributed.length : distributed.length - 1
    assert.ok(result.stdout.includes(`distributed=${passed}/${distributed.length}`))
    assert.ok(result.stdout.includes(isRegular ? regular : distributed[0]))
    if (mode === 'fail') assert.ok(result.stdout.includes(`failed: ${distributed[0]}`))
    assert.equal(result.commands.filter(line => line.startsWith('image rm ')).length, 2)
  }
})
