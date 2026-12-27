/** The release gate keeps every active repository version source aligned. */

import assert from 'node:assert/strict'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { spawnSync } from 'node:child_process'
import { tmpdir } from 'node:os'
import test from 'node:test'
import path from 'node:path'

import { repositoryRoot } from '../../../lib/repo-root.mjs'
import { checkAlignment } from '../check-version-alignment.mjs'

const POM = (version, property = version) => `<project>
  <parent><groupId>g</groupId><artifactId>p</artifactId><version>9.9.9</version></parent>
  <groupId>fun.fengwk.kk-studio</groupId>
  <version>${version}</version>
  <properties><kk-studio.version>${property}</kk-studio.version></properties>
</project>`
const IDE_EXTENSION_PACKAGE = (version) => JSON.stringify({ name: 'kk-studio-ide-bridge', version })
const FRONTEND_PACKAGE = (version) => JSON.stringify({ name: 'kk-studio-frontend', version })
const FRONTEND_LOCK = (version, workspaceVersion = version) => JSON.stringify({
  name: 'kk-studio-frontend',
  version,
  lockfileVersion: 3,
  packages: {
    '': {
      name: 'kk-studio-frontend',
      version: workspaceVersion,
      dependencies: { react: '^19.0.0' },
    },
    'node_modules/react': { version: '19.9.9' },
  },
})
const GO_CONFIG = (version) => `package config\n\nvar DaemonVersion = "${version}"\n`
const inputs = (
  version,
  {
    property = version,
    ideExtensionPackageVersion = version,
    frontendPackageVersion = version,
    frontendLockVersion = version,
    frontendLockWorkspaceVersion = frontendLockVersion,
    frontendLockJson = FRONTEND_LOCK(frontendLockVersion, frontendLockWorkspaceVersion),
    goVersion = version,
  } = {},
) => ({
  pomXml: POM(version, property),
  ideExtensionPackageJson: IDE_EXTENSION_PACKAGE(ideExtensionPackageVersion),
  frontendPackageJson: FRONTEND_PACKAGE(frontendPackageVersion),
  frontendPackageLockJson: frontendLockJson,
  daemonConfig: GO_CONFIG(goVersion),
})

test('test intent: aligned Go and application versions pass and the tag must carry a v prefix', () => {
  assert.deepEqual(checkAlignment(inputs('1.2.3')), { expected: '1.2.3', mismatches: [] })
  const version = `1.2.3+${'a'.repeat(58)}`
  assert.deepEqual(checkAlignment({ ...inputs(version), tag: `v${version}` }), { expected: version, mismatches: [] })
})

test('test intent: each active runtime and package version source is compared to the root version', () => {
  const result = checkAlignment({
    ...inputs('1.2.3', {
      property: '1.2.4',
      goVersion: '1.2.2',
      ideExtensionPackageVersion: '1.2.0',
      frontendPackageVersion: '1.2.6',
      frontendLockVersion: '1.2.7',
      frontendLockWorkspaceVersion: '1.2.8',
    }),
    tag: 'v1.2.5',
  })
  assert.equal(result.mismatches.length, 7)
  assert.ok(result.mismatches.some((line) => line.startsWith('server/pom.xml kk-studio.version is "1.2.4"')))
  assert.ok(result.mismatches.some((line) => line.startsWith('environment/internal/config/version.go DaemonVersion is "1.2.2"')))
  assert.ok(result.mismatches.some((line) => line.startsWith('environment/ide-extension/package.json version is "1.2.0"')))
  assert.ok(result.mismatches.some((line) => line.startsWith('client/web/package.json version is "1.2.6"')))
  assert.ok(result.mismatches.some((line) => line.startsWith('client/web/package-lock.json version is "1.2.7"')))
  assert.ok(result.mismatches.some((line) => line.startsWith('client/web/package-lock.json packages[""].version is "1.2.8"')))
  assert.ok(result.mismatches.some((line) => line.startsWith('release tag "v1.2.5" is "1.2.5"')))
})

test('test intent: missing or ambiguous Go and package versions and invalid tags fail closed', () => {
  assert.throws(() => checkAlignment({ ...inputs('1'), pomXml: '<project></project>' }), /root <version>/)
  assert.throws(() => checkAlignment({ ...inputs('1'), ideExtensionPackageJson: '{}' }), /daemon IDE extension package version/)
  assert.throws(() => checkAlignment({ ...inputs('1'), frontendPackageJson: '{}' }), /frontend package version/)
  const lockCases = [
    [{ frontendPackageLockJson: undefined }, /cannot read client\/web\/package-lock\.json/],
    [{ frontendPackageLockJson: '{' }, SyntaxError],
    [{ frontendPackageLockJson: JSON.stringify({ packages: { '': { version: '1' } } }) }, /frontend lock file version/],
    [{ frontendPackageLockJson: JSON.stringify({ version: ' ', packages: { '': { version: '1' } } }) }, /frontend lock file version/],
    [{ frontendPackageLockJson: JSON.stringify({ version: '1' }) }, /packages\[""\]/],
    [{ frontendPackageLockJson: JSON.stringify({ version: '1', packages: [] }) }, /packages\[""\]/],
    [{ frontendPackageLockJson: JSON.stringify({ version: '1', packages: { '': { name: 'kk-studio-frontend' } } }) }, /lock file workspace version/],
    [{ frontendPackageLockJson: JSON.stringify({ version: '1', packages: { '': { version: '' } } }) }, /lock file workspace version/],
  ]
  for (const [override, expected] of lockCases) {
    assert.throws(() => checkAlignment({ ...inputs('1'), ...override }), expected, JSON.stringify(override))
  }
  assert.throws(
    () => checkAlignment({ ...inputs('1'), daemonConfig: undefined }),
    /cannot read the daemon version from environment\/internal\/config\/version\.go/,
  )
  assert.throws(() => checkAlignment({ ...inputs('1'), daemonConfig: 'const DaemonVersion = version\n' }), /exactly one literal/)
  assert.throws(() => checkAlignment({ ...inputs('1'), daemonConfig: `${GO_CONFIG('1')}${GO_CONFIG('1')}` }), /exactly one literal/)
  for (const tag of ['', ' ', ' v1.2.3', 'v1.2.3 ', 'refs/heads/1.2.3', 'v', '1.2.3', `v${'a'.repeat(65)}`]) {
    assert.throws(() => checkAlignment({ ...inputs('1.2.3'), tag }), /invalid RELEASE_TAG/, JSON.stringify(tag))
  }
})

test('test intent: CLI lists only daemon sources and available optional package sources', () => {
  const root = repositoryRoot()
  const version = /<version>([^<]+)<\/version>/.exec(readFileSync(path.join(root, 'server/pom.xml'), 'utf8'))[1]
  const env = { ...process.env }
  delete env.RELEASE_TAG
  const result = spawnSync(process.execPath, [path.join(root, 'scripts/dev/verify/repository/check-version-alignment.mjs')], {
    cwd: root,
    env,
    encoding: 'utf8',
  })
  assert.equal(result.status, 0, result.stderr)
  const sources = [
    'server/pom.xml',
    'kk-studio.version',
    ...(requireExists(root, 'environment/ide-extension/package.json') ? ['environment/ide-extension/package.json'] : []),
    ...(requireExists(root, 'client/web/package.json') ? ['client/web/package.json'] : []),
    ...(requireExists(root, 'client/web/package.json') && requireExists(root, 'client/web/package-lock.json')
      ? ['client/web/package-lock.json']
      : []),
    'environment/internal/config/version.go',
  ]
  assert.equal(result.stdout, `repository version ${version} is aligned across ${sources.slice(0, -1).join(', ')} and ${sources.at(-1)}\n`)
})

test('test intent: CLI strictly rejects a tag that differs from the aligned repository version', () => {
  const root = repositoryRoot()
  const version = /<version>([^<]+)<\/version>/.exec(readFileSync(path.join(root, 'server/pom.xml'), 'utf8'))[1]
  const run = (tag) => spawnSync(process.execPath, [path.join(root, 'scripts/dev/verify/repository/check-version-alignment.mjs')], {
    cwd: root,
    env: { ...process.env, RELEASE_TAG: tag },
    encoding: 'utf8',
  })
  const aligned = run(`v${version}`)
  assert.equal(aligned.status, 0, aligned.stderr)
  assert.ok(aligned.stdout.includes(`and release tag v${version}\n`))
  assert.equal(run(`v${version}-drift`).status, 1)
  for (const tag of ['', ' ', ' v1.2.3', 'v1.2.3 ', 'refs/heads/1.2.3']) {
    const result = run(tag)
    assert.equal(result.status, 1, JSON.stringify(tag))
    assert.match(result.stderr, /invalid RELEASE_TAG/)
  }
})

test('test intent: a launcher that pins a release JAR version fails the alignment gate', () => {
  // 夹具仓库只需可对齐的版本源；脚本递归扫描必须覆盖 e2e 子目录。
  withVersionFixture((root) => {
    const launcher = path.join(root, 'scripts/dev/verify/e2e/lib.sh')
    mkdirSync(path.dirname(launcher), { recursive: true })
    writeFileSync(launcher, 'BACKEND_JAR="$REPO_ROOT/web/target/kk-studio-web-1.2.3.jar"\n')
    let result = runAlignmentGate(root)
    assert.equal(result.status, 1, result.stderr)
    assert.match(result.stderr, /scripts\/dev\/verify\/e2e\/lib\.sh:1 hard-codes the distribution JAR version/)

    writeFileSync(launcher, 'BACKEND_JAR="$REPO_ROOT/web/target/kk-studio-web-$version.jar"\n')
    result = runAlignmentGate(root)
    assert.equal(result.status, 0, result.stderr)
  })
})

test('test intent: the lock file checks only the project version fields and ignores dependency versions', () => {
  const lock = (version, workspaceVersion, dependencyVersion) => JSON.stringify({
    name: 'kk-studio-frontend',
    version,
    lockfileVersion: 3,
    packages: {
      '': { name: 'kk-studio-frontend', version: workspaceVersion },
      'node_modules/react': { version: dependencyVersion },
      'node_modules/@scope/pkg': { version: dependencyVersion },
    },
  })
  const aligned = { ...inputs('1.2.3'), frontendPackageLockJson: lock('1.2.3', '1.2.3', '999.0.0') }
  assert.deepEqual(checkAlignment(aligned), { expected: '1.2.3', mismatches: [] })
  const rootDrift = checkAlignment({ ...aligned, frontendPackageLockJson: lock('1.2.4', '1.2.3', '1.2.3') })
  assert.deepEqual(rootDrift.mismatches, ['client/web/package-lock.json version is "1.2.4", expected "1.2.3"'])
  const workspaceDrift = checkAlignment({ ...aligned, frontendPackageLockJson: lock('1.2.3', '1.2.2', '1.2.3') })
  assert.deepEqual(workspaceDrift.mismatches, [
    'client/web/package-lock.json packages[""].version is "1.2.2", expected "1.2.3"',
  ])
})

test('test intent: CLI fails when the frontend lock file is missing or either project version drifts', () => {
  withVersionFixture((root) => {
    mkdirSync(path.join(root, 'client/web'), { recursive: true })
    writeFileSync(path.join(root, 'client/web/package.json'), FRONTEND_PACKAGE('1.2.3'))
    let result = runAlignmentGate(root)
    assert.equal(result.status, 1)
    assert.match(result.stderr, /cannot read client\/web\/package-lock\.json/)

    writeFileSync(path.join(root, 'client/web/package-lock.json'), FRONTEND_LOCK('1.2.3'))
    result = runAlignmentGate(root)
    assert.equal(result.status, 0, result.stderr)
    assert.ok(result.stdout.includes('client/web/package.json, client/web/package-lock.json and environment/internal/config/version.go'))

    writeFileSync(path.join(root, 'client/web/package-lock.json'), FRONTEND_LOCK('1.2.4'))
    result = runAlignmentGate(root)
    assert.equal(result.status, 1)
    assert.match(result.stderr, /client\/web\/package-lock\.json version is "1\.2\.4"/)

    writeFileSync(path.join(root, 'client/web/package-lock.json'), FRONTEND_LOCK('1.2.3', '1.2.5'))
    result = runAlignmentGate(root)
    assert.equal(result.status, 1)
    assert.match(result.stderr, /client\/web\/package-lock\.json packages\[""\]\.version is "1\.2\.5"/)
  })
})

const MODULE_POM = (parentArtifactId, parentVersion, parentGroupId = 'fun.fengwk.kk-studio') => `<project>
  <parent><groupId>${parentGroupId}</groupId><artifactId>${parentArtifactId}</artifactId>${parentVersion === undefined ? '' : `<version>${parentVersion}</version>`}</parent>
  <artifactId>child</artifactId>
</project>`

test('test intent: CLI checks module parent versions including indirect aggregator parents and skips build output and external parents', () => {
  withVersionFixture((root) => {
    const writeModule = (rel, xml) => {
      const target = path.join(root, 'server', rel)
      mkdirSync(path.dirname(target), { recursive: true })
      writeFileSync(target, xml)
    }
    // 聚合器间接父：harness/pom.xml 与 harness/model/pom.xml
    writeModule('harness/pom.xml', MODULE_POM('kk-studio-parent', '1.2.3'))
    writeModule('harness/model/pom.xml', MODULE_POM('kk-studio-harness', '1.2.3'))
    writeModule('harness/target/classes/pom.xml', MODULE_POM('kk-studio-harness', '0.0.1'))
    writeModule('external/pom.xml', MODULE_POM('spring-boot-starter-parent', '3.3.3', 'org.springframework.boot'))
    assert.equal(runAlignmentGate(root).status, 0)

    writeModule('harness/model/pom.xml', MODULE_POM('kk-studio-harness', '0.9.0'))
    let result = runAlignmentGate(root)
    assert.equal(result.status, 1)
    assert.match(result.stderr, /server\/harness\/model\/pom\.xml parent version is "0\.9\.0", expected "1\.2\.3"/)

    writeModule('harness/model/pom.xml', MODULE_POM('kk-studio-harness', undefined))
    result = runAlignmentGate(root)
    assert.equal(result.status, 1)
    assert.match(result.stderr, /server\/harness\/model\/pom\.xml parent version is null/)

    writeModule('harness/model/pom.xml', '<project><artifactId>orphan</artifactId></project>')
    result = runAlignmentGate(root)
    assert.equal(result.status, 1)
    assert.match(result.stderr, /server\/harness\/model\/pom\.xml is missing a project <parent>/)
  })
})

function runAlignmentGate(root) {
  const env = { ...process.env, KK_STUDIO_REPO_ROOT: root }
  delete env.RELEASE_TAG
  return spawnSync(process.execPath, [path.join(repositoryRoot(), 'scripts/dev/verify/repository/check-version-alignment.mjs')], {
    cwd: repositoryRoot(),
    env,
    encoding: 'utf8',
  })
}

/** 临时仓库根：只有对齐的版本源，脚本目录由用例自己填充。 */
function withVersionFixture(body) {
  const root = mkdtempSync(path.join(tmpdir(), 'kk-version-gate-'))
  try {
    mkdirSync(path.join(root, 'server'), { recursive: true })
    writeFileSync(path.join(root, 'server/pom.xml'), POM('1.2.3'))
    mkdirSync(path.join(root, 'environment/internal/config'), { recursive: true })
    writeFileSync(path.join(root, 'environment/internal/config/version.go'), GO_CONFIG('1.2.3'))
    return body(root)
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
}

function requireExists(root, relativePath) {
  try {
    readFileSync(path.join(root, relativePath))
    return true
  } catch {
    return false
  }
}
