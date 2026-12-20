import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import {
  mkdtempSync,
  mkdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../../lib/repo-root.mjs'
import { inspectReactor, mergeCoverage } from '../../../ci/merge-java-coverage.mjs'

const ROOT = repositoryRoot()
const SCRIPT = path.join(ROOT, 'scripts/dev/ci/merge-java-coverage.mjs')

function writeFile(root, relativePath, content) {
  const file = path.join(root, relativePath)
  mkdirSync(path.dirname(file), { recursive: true })
  writeFileSync(file, content)
}

function createFixture() {
  const root = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-java-coverage-'))
  writeFile(root, 'pom.xml', '<project><modules><module>module-a</module><module>module-b</module></modules></project>\n')
  writeFile(root, 'module-a/pom.xml', '<project><build><plugins><plugin><artifactId>jacoco-maven-plugin</artifactId><executions><execution><id>check-merged-line-coverage</id><goals><goal>check</goal></goals></execution></executions></plugin></plugins></build></project>\n')
  writeFile(root, 'module-b/pom.xml', '<project/>\n')
  return root
}

function addShardData(root, { missingShard, missingModule } = {}) {
  for (let shard = 1; shard <= 10; shard += 1) {
    if (shard === missingShard) {
      continue
    }
    for (const module of ['module-a', 'module-b']) {
      if (module === missingModule) {
        continue
      }
      writeFile(root, `artifacts/java-shard-${shard}/${module}/target/jacoco.exec`, Buffer.from([shard, module === 'module-a' ? 1 : 2]))
    }
  }
}

test('reactor checks accept the repository and reject non-shared JaCoCo check ids', () => {
  const realReactor = inspectReactor(ROOT)
  assert.ok(realReactor.coverageModules.includes('apps/chat-space'))
  assert.ok(realReactor.checkedModules.includes('mux'))
  assert.ok(!realReactor.checkedModules.includes('apps/chat-space'))

  const fixture = createFixture()
  try {
    writeFile(fixture, 'module-b/pom.xml', '<project><build><plugins><plugin><artifactId>jacoco-maven-plugin</artifactId><executions><execution><id>unexpected-check</id><goals><goal>check</goal></goals></execution></executions></plugin></plugins></build></project>\n')
    assert.throws(() => inspectReactor(fixture), /unsupported JaCoCo check execution id 'unexpected-check' in module-b\/pom.xml/u)
  } finally {
    rmSync(fixture, { recursive: true, force: true })
  }
})

test('CLI stdout is only the shared-check Maven project selection', () => {
  const fixture = createFixture()
  try {
    addShardData(fixture)
    const result = spawnSync(process.execPath, [SCRIPT, path.join(fixture, 'artifacts')], { cwd: fixture, encoding: 'utf8' })
    assert.equal(result.status, 0, result.stderr)
    assert.equal(result.stdout, 'module-a\n')
  } finally {
    rmSync(fixture, { recursive: true, force: true })
  }
})

test('all reactor execution data is concatenated, including modules without a check', () => {
  const fixture = createFixture()
  try {
    addShardData(fixture)
    mergeCoverage(fixture, path.join(fixture, 'artifacts'))
    assert.deepEqual(readFileSync(path.join(fixture, 'module-a/target/jacoco.exec')), Buffer.concat(Array.from({ length: 10 }, (_, index) => Buffer.from([index + 1, 1]))))
    assert.deepEqual(readFileSync(path.join(fixture, 'module-b/target/jacoco.exec')), Buffer.concat(Array.from({ length: 10 }, (_, index) => Buffer.from([index + 1, 2]))))
  } finally {
    rmSync(fixture, { recursive: true, force: true })
  }
})

test('missing expected shard artifact directories fail', () => {
  const fixture = createFixture()
  try {
    addShardData(fixture, { missingShard: 10 })
    assert.throws(() => mergeCoverage(fixture, path.join(fixture, 'artifacts')), /missing expected shard artifact directory/u)
  } finally {
    rmSync(fixture, { recursive: true, force: true })
  }
})

test('expected shard directories without any .exec data fail', () => {
  const fixture = createFixture()
  try {
    addShardData(fixture, { missingShard: 10 })
    mkdirSync(path.join(fixture, 'artifacts/java-shard-10'), { recursive: true })
    assert.throws(() => mergeCoverage(fixture, path.join(fixture, 'artifacts')), /contains no module jacoco\.exec data/u)
  } finally {
    rmSync(fixture, { recursive: true, force: true })
  }
})

test('test modules without merged execution data fail even when other modules have data', () => {
  const fixture = createFixture()
  try {
    // The packaging runner sees compiled tests even if the planner saw no source file.
    writeFile(fixture, 'module-b/target/test-classes/example/GeneratedTest.class', '')
    addShardData(fixture, { missingModule: 'module-b' })
    assert.throws(() => mergeCoverage(fixture, path.join(fixture, 'artifacts')), /no merged JaCoCo execution data for required module: module-b/u)
  } finally {
    rmSync(fixture, { recursive: true, force: true })
  }
})
