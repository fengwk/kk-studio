import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, statSync, utimesSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { repositoryRoot } from '../../../lib/repo-root.mjs'

const root = repositoryRoot()
const parent = readFileSync(path.join(root, 'server/pom.xml'), 'utf8')
const daemon = readFileSync(path.join(root, 'server/platform/daemon-server/pom.xml'), 'utf8')
const protocVersion = parent.match(/<protobuf.version>([^<]+)<\/protobuf.version>/u)[1]
const pluginVersion = parent.match(/<artifactId>protobuf-maven-plugin<\/artifactId>\s*<version>([^<]+)<\/version>/u)[1]
const plugins = [...daemon.matchAll(/<plugin>[\s\S]*?<\/plugin>/gu)].map(([plugin]) => plugin)
  .filter((plugin) => /<artifactId>(protobuf-maven-plugin|maven-antrun-plugin)<\/artifactId>/u.test(plugin))
  .join('\n')
  .replace('<artifactId>protobuf-maven-plugin</artifactId>', `<artifactId>protobuf-maven-plugin</artifactId><version>${pluginVersion}</version>`)
const properties = daemon.match(/<properties>([\s\S]*?)<\/properties>/u)?.[1] ?? ''
const extensions = daemon.match(/<extensions>[\s\S]*?<\/extensions>/u)[0]

test('daemon protobuf generation skips unchanged inputs and invalidates for a new protoc or removed sources', () => {
  // The old timestamp-only check skipped both the protoc change and deletion of older .proto files.
  // Use the real generation plugins with no reactor dependencies and only two small schemas.
  const dir = mkdtempSync(path.join(tmpdir(), 'kk-proto-generation-'))
  const env = {
    ...process.env,
    JAVA_HOME: process.env.JAVA_HOME_21 || process.env.JAVA_HOME_21_X64 || process.env.JAVA_HOME || '',
  }
  const generate = (version = protocVersion) => {
    const result = spawnSync('mvn', ['-B', '-ntp', `-Dprotobuf.version=${version}`, 'generate-sources'], {
      cwd: dir, env, encoding: 'utf8', timeout: 120_000, shell: process.platform === 'win32',
    })
    assert.equal(result.error, undefined)
    assert.equal(result.status, 0, result.stdout + result.stderr)
  }
  try {
    writeFileSync(path.join(dir, 'pom.xml'), `<project>
      <modelVersion>4.0.0</modelVersion>
      <groupId>fixture</groupId><artifactId>generation</artifactId><version>1</version>
      <properties>${properties}</properties>
      <build>${extensions}<plugins>${plugins}</plugins></build>
    </project>`)
    const protoDir = path.join(dir, 'src/main/protocol')
    const output = path.join(dir, 'target/generated-sources/protobuf/java/fixture')
    const keep = path.join(output, 'Kept.java')
    const drop = path.join(output, 'Removed.java')
    const old = new Date('2020-01-01T00:00:00Z')
    mkdirSync(protoDir, { recursive: true })
    for (const name of ['Kept', 'Removed']) {
      const proto = path.join(protoDir, `${name}.proto`)
      writeFileSync(proto, `syntax = "proto3"; package fixture; option java_multiple_files = true; message ${name} {}`)
      utimesSync(proto, old, old)
    }

    // Generate with an older real protoc, then prove that the pinned generator replaces it.
    generate('3.22.3')
    const previousOutput = readFileSync(keep, 'utf8')
    assert.ok(existsSync(drop))
    generate()
    assert.notEqual(readFileSync(keep, 'utf8'), previousOutput, 'changing protoc must regenerate Java')
    const generatedAt = statSync(keep).mtimeMs
    generate()
    assert.equal(statSync(keep).mtimeMs, generatedAt, 'unchanged inputs must not rewrite Java')

    rmSync(path.join(protoDir, 'Removed.proto'))
    generate()
    assert.ok(existsSync(keep))
    assert.equal(existsSync(drop), false, 'removed source must not leave generated Java behind')
    rmSync(path.join(protoDir, 'Kept.proto'))
    generate()
    assert.equal(existsSync(output), false, 'removing the last source must also clear generated Java')
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})
