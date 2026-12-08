import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { repositoryRoot } from '../../../lib/repo-root.mjs'

const root = repositoryRoot()
const daemonCi = readFileSync(`${root}/.github/workflows/daemon-ci.yml`, 'utf8')
const release = readFileSync(`${root}/.github/workflows/daemon-release.yml`, 'utf8')
const docker = readFileSync(`${root}/.github/workflows/docker-publish.yml`, 'utf8')
const dockerJob = (id) => docker.split(`\n  ${id}:\n`)[1]?.split(/\n  [\w-]+:\n/)[0]

test('daemon CI is reusable and compiles all six supported static targets', () => {
  assert.match(daemonCi, /workflow_call:/)
  assert.match(daemonCi, /CGO_ENABLED=0 go build/)
  for (const target of ['linux/amd64', 'linux/arm64', 'darwin/amd64', 'darwin/arm64', 'windows/amd64', 'windows/arm64']) {
    assert.ok(daemonCi.includes(target), `missing target ${target}`)
  }
})

test('release and Docker gates reuse Daemon CI', () => {
  for (const workflow of [release, docker]) {
    assert.match(workflow, /uses: \.\/\.github\/workflows\/daemon-ci\.yml/)
    assert.doesNotMatch(workflow, /^ {2}(quality|test):/m)
  }
})

test('Java integration tests build their own daemon with the configured Go toolchain', () => {
  const shard = dockerJob('java_shard')
  assert.match(shard, /uses: actions\/setup-go@/)
  assert.match(shard, /go-version-file: daemon\/go\.mod/)
  assert.match(shard, /mvn -B -ntp test "-Dsurefire\.excludesFile=\$excludes"/)
  assert.doesNotMatch(docker, /-Ddaemon\.bin/)
})

test('Docker pull requests reuse Java gates without entering the publish path', () => {
  const [nonPublish, publish] = docker.split('\n  publish:\n')
  // Pin the PR trigger and job boundaries without running Maven or publishing anything.
  assert.match(nonPublish, /^  pull_request:\n    branches:\n      - main\n      - dev\n(?=  \w+:)/m)
  assert.doesNotMatch(nonPublish, /^  pull_request_target:/m)
  assert.match(nonPublish, /^permissions:\n  contents: read\n\n/m)
  assert.doesNotMatch(nonPublish, /\bsecrets\s*(?:\.|\[|:\s*inherit\b)|docker\/(?:login|build-push)-action@/)
  assert.doesNotMatch(nonPublish, /uses: actions\/checkout@[^\n]+\n(?!        with:\n          persist-credentials: false\n)/)

  const validate = dockerJob('validate')
  for (const job of [validate, dockerJob('java_shard')]) {
    assert.match(job, /if: github\.event_name == 'pull_request' \|\| github\.ref_name == 'main' \|\| \(github\.event_name == 'workflow_dispatch' && inputs\.validate_only\)\n/)
  }
  assert.match(validate, /mvn -B -ntp -Pdistribution -DskipTests package/)
  assert.match(validate, /jacoco:merge@merge-chat-space-coverage jacoco:check@check-chat-space-merged-coverage/)
  assert.match(validate, /-Dtest=WebApplicationStartupSubprocessTest/)
  assert.match(validate, /name: Stage the verified distribution artifact\n        if: github\.event_name != 'pull_request'\n/)
  assert.match(validate, /name: Upload the verified distribution artifact\n        if: github\.event_name != 'pull_request'\n        uses: actions\/upload-artifact@/)
  assert.match(publish, /if: >-\n      \$\{\{\n        always\(\)\n        && !cancelled\(\)\n        && \(github\.event_name == 'push' \|\| github\.event_name == 'workflow_dispatch'\)\n/)
})

test('parallel Java gates merge all eight shards before handing the smoke-tested JAR to publish', () => {
  // Keep the scheduling and failure gates explicit: publishing never races test or coverage completion.
  const shard = dockerJob('java_shard')
  const validate = dockerJob('validate')
  const publish = dockerJob('publish')
  for (const id of ['java_shard', 'validate', 'validate_frontend', 'daemon_ci']) {
    assert.doesNotMatch(dockerJob(id), /^    needs:/m)
  }
  assert.match(dockerJob('preflight'), /uses: \.\/\.github\/actions\/repository-script-tests/)
  assert.match(shard, /shard: \[1, 2, 3, 4, 5, 6, 7, 8\]/)
  assert.match(shard, /name: java-shard-\$\{\{ matrix\.shard \}\}/)
  assert.match(shard, /name: java-surefire-shard-\$\{\{ matrix\.shard \}\}-attempt-\$\{\{ github\.run_attempt \}\}/)
  assert.match(shard, /-Dspotless\.check\.skip=true -Dcheckstyle\.skip=true -Djacoco\.haltOnFailure=false/)
  assert.match(validate, /permissions:\n      actions: read\n      contents: read/)
  assert.match(validate, /-Dtest=WebApplicationStartupSubprocessTest[^\n]*\n[^\n]*-Djacoco\.skip=true/)
  assert.match(validate, /wait-java-shards\.mjs[\s\S]*pattern: java-shard-\*[\s\S]*merge-java-coverage\.mjs[\s\S]*jacoco:check@check-merged-line-coverage[\s\S]*jacoco:check@check-chat-space-merged-coverage[\s\S]*Upload the verified distribution artifact/)
  assert.doesNotMatch(validate, /jacoco:check@[^\n]*-Djacoco\.haltOnFailure=false/)
  assert.match(publish, /name: build and push image/)
  assert.match(publish, /needs:\n      - preflight\n      - validate\n      - java_shard\n      - validate_frontend\n      - daemon_ci/)
  assert.match(publish, /github\.ref_name == 'main'[\s\S]*needs\.java_shard\.result == 'success'[\s\S]*github\.ref_name != 'main'[\s\S]*needs\.java_shard\.result == 'skipped'/)
})

test('manual release dispatch stages and smokes but does not publish', () => {
  assert.match(release, /workflow_dispatch:/)
  assert.match(release, /daemon_ci:\n    name: Daemon CI\n    if: github\.event_name == 'push'/)
  assert.match(release, /stage:\n    name: build and stage daemon release\n    needs:\n      - daemon_ci\n    if: \$\{\{ always\(\) && \(github\.event_name == 'workflow_dispatch' \|\| needs\.daemon_ci\.result == 'success'\) \}\}/)
  assert.match(release, /daemon\/release/)
  assert.match(release, /if: \$\{\{ github\.event_name == 'push' && startsWith\(github\.ref, 'refs\/tags\/'\) \}\}/)
  assert.match(release, /smoke_archives:\n    name: smoke staged archive[^\n]*\n    needs: stage\n    if: \$\{\{ always\(\) && needs\.stage\.result == 'success' \}\}/)
  assert.match(release, /name: Check documentation layout\n        if: github\.event_name != 'workflow_dispatch'/)
})
