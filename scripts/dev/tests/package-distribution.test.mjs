/** Distribution assembly contracts: decoupled frontend/IDE static inputs, content-hashed cache, and parallel Dockerfile stages. */

import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { chmodSync, copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { REPOSITORY_ROOT, readText } from './support/shell.mjs'

const PACKAGE_SCRIPT = path.join(REPOSITORY_ROOT, 'scripts/dev/package-distribution.sh')
const WEB_POM = readText(path.join(REPOSITORY_ROOT, 'server/web/pom.xml'))
const DOCKERFILE = readText(path.join(REPOSITORY_ROOT, 'deploy/local/Dockerfile'))

test('test intent: server/web/pom.xml decouples frontend builds and fails closed when distribution inputs are missing', () => {
  assert.match(WEB_POM, /<id>distribution<\/id>/u)
  assert.match(WEB_POM, /<id>verify-distribution-static-inputs<\/id>/u)
  assert.match(WEB_POM, /kk-studio\.frontend\.dist/u)
  assert.match(WEB_POM, /kk-studio\.ide\.static/u)
})

test('test intent: deploy/local/Dockerfile builds frontend, IDE static assets, and Java in independent parallel stages', () => {
  assert.match(DOCKERFILE, /^FROM node:24\.21\.0-bookworm-slim AS ide-static-builder$/m)
  assert.match(DOCKERFILE, /^FROM node:24\.21\.0-bookworm-slim AS frontend-builder$/m)
  assert.match(DOCKERFILE, /^FROM maven:3\.9\.11-eclipse-temurin-21 AS builder$/m)
  assert.match(DOCKERFILE, /COPY --from=frontend-builder \/build\/frontend-dist \/build\/frontend-dist/u)
  assert.match(DOCKERFILE, /COPY --from=ide-static-builder \/build\/ide-static \/build\/ide-static/u)
  assert.match(DOCKERFILE, /-Dkk-studio\.frontend\.dist=\/build\/frontend-dist/u)
  assert.match(DOCKERFILE, /-Dkk-studio\.ide\.static=\/build\/ide-static/u)
})

test('test intent: package-distribution.sh reuses cached IDE assets and supplies frontend inputs even after Maven clean', () => {
  const root = mkdtempSync(path.join(tmpdir(), 'kk-package-dist-'))
  try {
    const repo = path.join(root, 'repo')
    const bin = path.join(root, 'bin')
    const jdk = path.join(root, 'jdk21')
    const log = path.join(root, 'calls.log')
    mkdirSync(path.join(repo, '.git'), { recursive: true })
    mkdirSync(path.join(repo, 'scripts/dev/lib'), { recursive: true })
    mkdirSync(path.join(repo, 'client/web'), { recursive: true })
    mkdirSync(path.join(repo, 'environment'), { recursive: true })
    mkdirSync(path.join(repo, 'server'), { recursive: true })
    mkdirSync(bin, { recursive: true })
    mkdirSync(path.join(jdk, 'bin'), { recursive: true })

    for (const lib of ['repo-root.sh', 'toolchain.sh']) {
      copyFileSync(path.join(REPOSITORY_ROOT, 'scripts/dev/lib', lib), path.join(repo, 'scripts/dev/lib', lib))
    }
    copyFileSync(PACKAGE_SCRIPT, path.join(repo, 'scripts/dev/package-distribution.sh'))
    writeFileSync(path.join(repo, 'environment/runtime-manifest.json'), '{"codeServerVersion":"1.0"}\n')
    writeFileSync(
      path.join(repo, 'scripts/dev/lib/stage-ide-static.mjs'),
      `import { mkdirSync, writeFileSync } from 'node:fs'
import path from 'node:path'
const out = process.argv[2]
mkdirSync(out, { recursive: true })
writeFileSync(path.join(out, 'manifest.json'), '{"ok":true}\\n')
process.stdout.write('STAGED_IDE_STATIC\\n')
`,
    )
    const java = path.join(jdk, 'bin/java')
    const javac = path.join(jdk, 'bin/javac')
    const setVersion = (major) => writeFileSync(java,
      `#!/usr/bin/env bash\necho 'openjdk version "${major}.0.1"' >&2\n`, { mode: 0o755 })
    writeFileSync(
      path.join(bin, 'npm'),
      `#!/usr/bin/env bash
set -eu
printf 'NPM %s\\n' "$*" >> "$CALLS_LOG"
out_dir=
prev=
for arg in "$@"; do
  if [ "$prev" = --outDir ]; then
    out_dir="$arg"
  fi
  prev="$arg"
done
if [ -n "$out_dir" ]; then
  mkdir -p "$out_dir"
  printf '<!doctype html>\\n' > "$out_dir/index.html"
fi
`,
    )
    chmodSync(path.join(bin, 'npm'), 0o755)
    writeFileSync(
      path.join(bin, 'mvn'),
      `#!/usr/bin/env bash
set -eu
printf 'MVN %s\\n' "$*" >> "$CALLS_LOG"
for arg in "$@"; do
  case "$arg" in
    -Dkk-studio.frontend.dist=*) frontend_dist="\${arg#*=}" ;;
    clean) rm -rf server/web/target ;;
    package) cat "$frontend_dist/index.html" >> "$CALLS_LOG" ;;
  esac
done
`,
    )
    chmodSync(path.join(bin, 'mvn'), 0o755)

    const runOnce = (args = [], frontendDist = '', env = {}) =>
      spawnSync('bash', [path.join(repo, 'scripts/dev/package-distribution.sh'), ...args], {
        cwd: repo,
        encoding: 'utf8',
        env: {
          ...process.env,
          PATH: `${bin}${path.delimiter}${process.env.PATH}`,
          JAVA_HOME_21: jdk,
          CALLS_LOG: log,
          KK_STUDIO_REPO_ROOT: repo,
          FRONTEND_DIST_DIR: frontendDist,
          IDE_STATIC_DIR: '',
          ...env,
        },
      })

    const missingJdk = runOnce([], '', { JAVA_HOME_21: '', JAVA_HOME: '' })
    assert.equal(missingJdk.status, 1, missingJdk.stdout + missingJdk.stderr)
    assert.equal(missingJdk.stderr.trim(), 'ERROR: JAVA_HOME_21 or JAVA_HOME must point to JDK 21')
    assert.equal(missingJdk.stdout, '')
    assert.equal(existsSync(log), false, 'must not invoke npm or Maven')
    assert.equal(existsSync(path.join(repo, 'runtime')), false, 'must not stage IDE assets')

    setVersion(21)
    const runtimeOnly = runOnce()
    writeFileSync(javac, '#!/usr/bin/env bash\nexit 0\n', { mode: 0o755 })
    setVersion(17)
    const oldVersion = runOnce()
    assert.deepEqual([runtimeOnly.status, oldVersion.status], [1, 1])
    for (const result of [runtimeOnly, oldVersion]) {
      assert.match(result.stderr, /JDK 21/u)
    }
    assert.equal(existsSync(log), false, 'invalid JDK must fail before npm or Maven')

    setVersion(21)
    const first = runOnce(['--all-modules'])
    assert.equal(first.status, 0, first.stdout + first.stderr)
    assert.match(first.stdout, /STAGED_IDE_STATIC/u)
    const firstCalls = readFileSync(log, 'utf8')
    assert.match(firstCalls, /^NPM --prefix .*\/client\/web ci$/m)
    assert.match(firstCalls, /^NPM --prefix .*\/client\/web run build -- --outDir .*\/server\/web\/target\/frontend-dist --emptyOutDir$/m)
    assert.match(firstCalls, /^MVN -f .*\/server\/pom\.xml -B -ntp -Pdistribution -DskipTests -Dkk-studio\.frontend\.dist=.*\/server\/web\/target\/frontend-dist -Dkk-studio\.ide\.static=.*\/runtime\/cache\/ide-static\/[0-9a-f]{16} package$/m)

    // Second run with unchanged manifest must reuse cached IDE static assets without re-staging.
    writeFileSync(log, '')
    const second = runOnce()
    assert.equal(second.status, 0, second.stdout + second.stderr)
    assert.doesNotMatch(second.stdout, /STAGED_IDE_STATIC/u)
    assert.match(second.stdout, /Reusing cached ide-static/u)
    const secondCalls = readFileSync(log, 'utf8')
    assert.match(secondCalls, /^NPM .* ci$/m)
    assert.match(secondCalls, /^MVN -f .*\/server\/pom\.xml -B -ntp -Pdistribution -DskipTests -pl web -am /m)

    writeFileSync(log, '')
    const clean = runOnce(['--clean'])
    assert.equal(clean.status, 0, clean.stdout + clean.stderr)
    const cleanCalls = readFileSync(log, 'utf8')
    assert.match(cleanCalls, /^MVN .* clean package$/m)
    assert.match(cleanCalls, /^<!doctype html>$/m)

    const prebuilt = path.join(repo, 'server/web/target/prebuilt-frontend')
    mkdirSync(prebuilt, { recursive: true })
    writeFileSync(path.join(prebuilt, 'index.html'), '<!-- prebuilt frontend -->\n')
    writeFileSync(log, '')
    const cleanWithPrebuilt = runOnce(['--all-modules', '--clean'], prebuilt)
    assert.equal(cleanWithPrebuilt.status, 0, cleanWithPrebuilt.stdout + cleanWithPrebuilt.stderr)
    const prebuiltCalls = readFileSync(log, 'utf8')
    assert.doesNotMatch(prebuiltCalls, /^NPM /m)
    assert.match(prebuiltCalls, /^MVN .* clean package$/m)
    assert.match(prebuiltCalls, /^<!-- prebuilt frontend -->$/m)
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})
