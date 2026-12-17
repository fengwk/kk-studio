import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import {
  cpSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  symlinkSync,
  writeFileSync,
} from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { repositoryRoot } from '../../../lib/repo-root.mjs'

const REPOSITORY_ROOT = repositoryRoot()
const CHECK_SCRIPT = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/repository/check.mjs')

function createRepositoryMirror() {
  const mirrorRoot = mkdtempSync(path.join(tmpdir(), 'kk-studio-structure-'))
  for (const entry of readdirSync(REPOSITORY_ROOT, { withFileTypes: true })) {
    if (
      entry.name === '.git' ||
      entry.name === '.workspace' ||
      entry.name === 'server' ||
      entry.name === 'docs'
    ) {
      continue
    }
    symlinkSync(
      path.join(REPOSITORY_ROOT, entry.name),
      path.join(mirrorRoot, entry.name),
      entry.isDirectory() ? 'dir' : 'file',
    )
  }

  // Mutable negative-test surfaces must be physical copies; build outputs are irrelevant.
  const copyOptions = {
    recursive: true,
    filter: (source) => path.basename(source) !== 'target',
  }
  const serverRoot = path.join(REPOSITORY_ROOT, 'server')
  const mirrorServer = path.join(mirrorRoot, 'server')
  mkdirSync(mirrorServer, { recursive: true })
  for (const entry of readdirSync(serverRoot, { withFileTypes: true })) {
    if (entry.name === 'harness') {
      continue
    }
    symlinkSync(
      path.join(serverRoot, entry.name),
      path.join(mirrorServer, entry.name),
      entry.isDirectory() ? 'dir' : 'file',
    )
  }
  cpSync(path.join(serverRoot, 'harness'), path.join(mirrorServer, 'harness'), copyOptions)
  cpSync(path.join(REPOSITORY_ROOT, 'docs'), path.join(mirrorRoot, 'docs'), copyOptions)

  return mirrorRoot
}

test('Daemon operations links to the current IDE reclamation heading', () => {
  // File existence alone passed while the link still pointed to a removed heading.
  const operations = readFileSync(path.join(REPOSITORY_ROOT, 'docs/operations/environment-daemon.md'), 'utf8')
  const ide = readFileSync(path.join(REPOSITORY_ROOT, 'docs/server/ide/spec.md'), 'utf8')
  const fragment = operations.match(/\]\(\.\.\/server\/ide\/spec\.md#([^)]*)\)/u)?.[1]
  const headings = [...ide.matchAll(/^#{1,6} (\S+)$/gmu)].map(([, heading]) => heading)
  assert.ok(headings.includes(fragment), `IDE heading not found: ${fragment}`)
})

test('documented reactor and Daemon golden counts match the repository', () => {
  // The old docs omitted mux and counted only 28 of the golden .bin files.
  const pom = readFileSync(path.join(REPOSITORY_ROOT, 'server/pom.xml'), 'utf8')
  const dev = readFileSync(path.join(REPOSITORY_ROOT, 'docs/dev/README.md'), 'utf8')
  const reactor = dev.split('Server 根 POM [`server/pom.xml`](../../server/pom.xml) 当前包含的子模块有：')[1]?.split('。')[0]
  assert.ok(reactor)
  for (const [, module] of pom.matchAll(/<module>([^<]+)<\/module>/gu)) {
    assert.ok(reactor.includes(`(../../server/${module})`), `undocumented root reactor module: ${module}`)
  }
  const readme = readFileSync(path.join(REPOSITORY_ROOT, 'environment/README.md'), 'utf8')
  const golden = readdirSync(path.join(REPOSITORY_ROOT, 'server/platform/daemon-server/src/main/protocol/golden'), { recursive: true })
  assert.equal(Number(readme.match(/all (\d+) binary fixtures/u)?.[1]), golden.filter((file) => file.endsWith('.bin')).length)
})

test('docs check fails when unexpected harness module directory is introduced', () => {
  // Test intent: ensure normal validation via the repository check immediately fails
  // if an unexpected harness module directory is introduced, without mutating the repository.
  const mirrorRoot = createRepositoryMirror()
  const unexpectedModuleDir = path.join(mirrorRoot, 'server/harness/unexpected-module')
  try {
    mkdirSync(unexpectedModuleDir, { recursive: true })
    assert.throws(
      () => {
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        })
      },
      (error) => {
        const stderr = error.stderr || ''
        return stderr.includes('server/harness directories mismatch')
      },
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('docs check ignores hidden Harness IDE metadata', () => {
  // Test intent: local dot-prefixed IDE metadata must not weaken the exact visible module inventory.
  const mirrorRoot = createRepositoryMirror()
  try {
    const settingsDir = path.join(mirrorRoot, 'server/harness/.settings')
    mkdirSync(settingsDir, { recursive: true })
    writeFileSync(path.join(settingsDir, 'org.eclipse.m2e.core.prefs'), 'activeProfiles=\n')

    const output = execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
      cwd: mirrorRoot,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
    })
    assert.equal(output.includes('PASS docs'), true, `expected PASS docs, got:\n${output}`)
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('docs check ignores residual shell directory containing only target and dot-prefixed IDE metadata', () => {
  // Test intent: leftover gitignored build/IDE folders from removed modules (e.g. target/ + .settings/ + .project)
  // must not break local validation, whereas any unignored file inside still fails module directory verification.
  const mirrorRoot = createRepositoryMirror()
  const residualDir = path.join(mirrorRoot, 'server/harness/removed-module')
  try {
    mkdirSync(path.join(residualDir, 'target/classes'), { recursive: true })
    mkdirSync(path.join(residualDir, '.settings'), { recursive: true })
    writeFileSync(path.join(residualDir, '.project'), '<projectDescription/>\n')
    writeFileSync(path.join(residualDir, '.classpath'), '<classpath/>\n')

    const output = execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
      cwd: mirrorRoot,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
    })
    assert.equal(output.includes('PASS docs'), true, `expected PASS docs, got:\n${output}`)

    writeFileSync(path.join(residualDir, 'pom.xml'), '<project/>\n')
    assert.throws(
      () => {
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        })
      },
      (error) => (error.stderr || '').includes('server/harness directories mismatch'),
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('docs check passes against an isolated physical mirror', () => {
  // Test intent: the repository itself must satisfy every documentation and structure gate.
  const mirrorRoot = createRepositoryMirror()
  try {
    const output = execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
      cwd: mirrorRoot,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
    })
    assert.equal(output.includes('PASS docs'), true, `expected PASS docs, got:\n${output}`)
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('docs check rejects unrelated SQL files next to the fixed documents', () => {
  // Test intent: the fixed docs inventory admits only the declared documents, so a second
  // design DDL or any other stray SQL file must be reported instead of silently accepted.
  const mirrorRoot = createRepositoryMirror()
  const check = () =>
    execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
      cwd: mirrorRoot,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
    })
  try {
    writeFileSync(path.join(mirrorRoot, 'docs/unrelated.sql'), 'select 1;\n')
    assert.throws(
      check,
      (error) => (error.stderr || '').includes('unexpected docs file: docs/unrelated.sql'),
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('docs check fails when harness module docs path is reintroduced', () => {
  // Test intent: ensure docs check rejects any docs directory or file under any harness module,
  // verifying that relative paths are reported and real repository is not mutated.
  const mirrorRoot = createRepositoryMirror()
  const realRuntimeDocsDir = path.join(REPOSITORY_ROOT, 'server/harness/runtime/docs')
  assert.equal(existsSync(realRuntimeDocsDir), false)

  try {
    const mirrorRuntimeDocsDir = path.join(mirrorRoot, 'server/harness/runtime/docs')
    mkdirSync(mirrorRuntimeDocsDir, { recursive: true })
    writeFileSync(path.join(mirrorRuntimeDocsDir, 'README.md'), '# Fixture local doc\n')

    assert.throws(
      () => {
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        })
      },
      (error) => {
        const stderr = error.stderr || ''
        return (
          stderr.includes('forbidden harness module docs path: server/harness/runtime/docs') &&
          stderr.includes('forbidden harness module docs path: server/harness/runtime/docs/README.md')
        )
      },
    )
    assert.equal(
      existsSync(realRuntimeDocsDir),
      false,
      'real repository must not contain server/harness/runtime/docs',
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('docs check fails when production package lacks package-info.java', () => {
  // Test intent: deleting package metadata from an existing production package must fail closed.
  const mirrorRoot = createRepositoryMirror()
  const packageInfoRelative =
    'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/thread/package-info.java'
  const realPackageInfo = path.join(REPOSITORY_ROOT, packageInfoRelative)
  const initialPackageInfo = readFileSync(realPackageInfo, 'utf8')
  const mirrorPackageInfo = path.join(mirrorRoot, packageInfoRelative)

  try {
    rmSync(mirrorPackageInfo)

    assert.throws(
      () => {
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        })
      },
      (error) => {
        const stderr = error.stderr || ''
        return stderr.includes(`missing package-info.java: ${packageInfoRelative}`)
      },
    )
    assert.equal(
      readFileSync(realPackageInfo, 'utf8'),
      initialPackageInfo,
      'real package-info.java must not be modified',
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('docs check fails when package-info Javadoc is empty or package declaration mismatches', () => {
  // Test intent: existing package metadata must contain documentation and declare its path package.
  const mirrorRoot = createRepositoryMirror()
  const packageInfoRelative =
    'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/thread/package-info.java'
  const expectedPackage = 'fun.fengwk.kkstudio.harness.api.thread'
  const realPackageInfo = path.join(REPOSITORY_ROOT, packageInfoRelative)
  const initialPackageInfo = readFileSync(realPackageInfo, 'utf8')
  const mirrorPackageInfo = path.join(mirrorRoot, packageInfoRelative)

  try {
    writeFileSync(mirrorPackageInfo, `/**\n * \n */\npackage ${expectedPackage};\n`)
    assert.throws(
      () => {
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        })
      },
      (error) => {
        const stderr = error.stderr || ''
        return stderr.includes(`empty package Javadoc in ${packageInfoRelative}`)
      },
    )

    const mismatchedPackage = 'fun.fengwk.kkstudio.harness.runtime.otherpkg'
    writeFileSync(
      mirrorPackageInfo,
      `/**\n * Valid javadoc.\n */\npackage ${mismatchedPackage};\n`,
    )
    assert.throws(
      () => {
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        })
      },
      (error) => {
        const stderr = error.stderr || ''
        return stderr.includes(
          `package declaration mismatch in ${packageInfoRelative}: expected '${expectedPackage}', found '${mismatchedPackage}'`,
        )
      },
    )

    assert.equal(
      readFileSync(realPackageInfo, 'utf8'),
      initialPackageInfo,
      'real package-info.java must not be modified',
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('web production must not compile-import opencli plugin classes', () => {
  // Test intent: the shipped web artifact must keep opencli a runtime-scoped choice; production sources
  // may never compile against it, while test-only composition roots are not part of the artifact boundary.
  const webMainDir = path.join(REPOSITORY_ROOT, 'server/web/src/main/java')
  if (!existsSync(webMainDir)) {
    return
  }
  function scan(dir) {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, entry.name)
      if (entry.isDirectory()) {
        scan(full)
      } else if (entry.name.endsWith('.java')) {
        const source = readFileSync(full, 'utf8')
        assert.equal(
          /^\s*import\s+(?:static\s+)?fun\.fengwk\.kkstudio\.plugin\.opencli\./mu.test(source),
          false,
          `forbidden compile import in ${path.relative(REPOSITORY_ROOT, full)}`,
        )
      }
    }
  }
  scan(webMainDir)
})

test('web architecture guard rejects undeclared harness imports and controller processors in isolation', () => {
  // Test intent: the repository check owns the web composition-root boundary, so undeclared
  // builtin/processor imports must fail closed even without a module-local architecture test.
  const mirrorRoot = createRepositoryMirror()
  try {
    const mirrorWeb = path.join(mirrorRoot, 'server/web')
    rmSync(mirrorWeb, { recursive: true, force: true })
    cpSync(path.join(REPOSITORY_ROOT, 'server/web'), mirrorWeb, {
      recursive: true,
      filter: (source) => path.basename(source) !== 'target',
    })
    writeFileSync(
      path.join(mirrorWeb, 'src/main/java/fun/fengwk/kkstudio/web/ArchGuardProbe.java'),
      'package fun.fengwk.kkstudio.web;\nimport fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;\npublic class ArchGuardProbe {}\n',
    )
    // web/controller 目录可以没有生产类；探针自带目录，避免夹具依赖仓库当前布局。
    const mirrorControllerDir = path.join(mirrorWeb, 'src/main/java/fun/fengwk/kkstudio/web/controller')
    mkdirSync(mirrorControllerDir, { recursive: true })
    writeFileSync(
      path.join(mirrorControllerDir, 'ArchGuardProbeController.java'),
      'package fun.fengwk.kkstudio.web.controller;\nimport fun.fengwk.kkstudio.harness.runtime.processor.ModelProcessor;\npublic class ArchGuardProbeController {}\n',
    )
    assert.throws(
      () => {
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        })
      },
      (error) => {
        const stderr = error.stderr || ''
        return (
          stderr.includes('web must use only declared Harness boundaries') &&
          stderr.includes('controllers must not depend on Harness runtime processors')
        )
      },
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('module boundary guard rejects a plugin depending on the platform runtime in isolation', () => {
  // Test intent: plugins reach the host only through the platform plugin SPI; a runtime dependency must fail closed.
  const mirrorRoot = createRepositoryMirror()
  try {
    const mirrorPlugins = path.join(mirrorRoot, 'server/plugins')
    rmSync(mirrorPlugins, { recursive: true, force: true })
    cpSync(path.join(REPOSITORY_ROOT, 'server/plugins'), mirrorPlugins, {
      recursive: true,
      filter: (source) => path.basename(source) !== 'target',
    })
    const mirrorOpencliPom = path.join(mirrorPlugins, 'opencli/pom.xml')
    const original = readFileSync(mirrorOpencliPom, 'utf8')
    const corrupted = original.replace(
      '</dependencies>',
      '    <dependency><groupId>fun.fengwk.kk-studio</groupId><artifactId>kk-studio-platform-runtime</artifactId></dependency>\n    </dependencies>',
    )
    writeFileSync(mirrorOpencliPom, corrupted)
    assert.throws(
      () => {
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        })
      },
      (error) => {
        const stderr = error.stderr || ''
        return stderr.includes('server/plugins/opencli must not depend on kk-studio-platform-runtime')
      },
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('web plugin import guard rejects forbidden static import in isolation', () => {
  // Test intent: production code compiling against any plugin implementation must fail closed,
  // keeping plugins runtime-scoped and the artifact boundary strict.
  const mirrorRoot = createRepositoryMirror()
  try {
    const mirrorWeb = path.join(mirrorRoot, 'server/web')
    rmSync(mirrorWeb, { recursive: true, force: true })
    cpSync(path.join(REPOSITORY_ROOT, 'server/web'), mirrorWeb, {
      recursive: true,
      filter: (source) => path.basename(source) !== 'target',
    })
    const mirrorWebMainDir = path.join(mirrorWeb, 'src/main/java/fun/fengwk/kkstudio/web/plugin')
    mkdirSync(mirrorWebMainDir, { recursive: true })
    const mainFile = path.join(mirrorWebMainDir, 'StaticImportGuard.java')
    writeFileSync(
      mainFile,
      'package fun.fengwk.kkstudio.web.plugin;\nimport static fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.ExecutionStatus.*;\npublic class StaticImportGuard {}\n',
    )
    assert.throws(
      () => {
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        })
      },
      (error) => {
        const stderr = error.stderr || ''
        return stderr.includes('web production must not import plugin implementations')
      },
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('module boundary guard rejects a harness driver depending on the platform runtime in isolation', () => {
  // Test intent: agent-builtin may only reach runtime/model/common; platform composition must not become a
  // reverse dependency for drivers, so the new allowlist entry must still fail closed.
  const mirrorRoot = createRepositoryMirror()
  try {
    const driverPom = path.join(mirrorRoot, 'server/harness/agent-builtin/pom.xml')
    const original = readFileSync(driverPom, 'utf8')
    writeFileSync(
      driverPom,
      original.replace(
        '</dependencies>',
        '    <dependency><groupId>fun.fengwk.kk-studio</groupId><artifactId>kk-studio-platform-runtime</artifactId></dependency>\n    </dependencies>',
      ),
    )
    assert.throws(
      () =>
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        }),
      (error) =>
        (error.stderr || '').includes(
          'server/harness/agent-builtin must not depend on kk-studio-platform-runtime',
        ),
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('module boundary guard rejects platform depending on an app in isolation', () => {
  // Test intent: platform never depends on apps; an app dependency must fail closed.
  const mirrorRoot = createRepositoryMirror()
  try {
    const mirrorPlatform = path.join(mirrorRoot, 'server/platform')
    rmSync(mirrorPlatform, { recursive: true, force: true })
    cpSync(path.join(REPOSITORY_ROOT, 'server/platform'), mirrorPlatform, {
      recursive: true,
      filter: (source) => path.basename(source) !== 'target',
    })
    const pom = path.join(mirrorPlatform, 'runtime/pom.xml')
    writeFileSync(
      pom,
      readFileSync(pom, 'utf8').replace(
        '</dependencies>',
        '    <dependency><groupId>fun.fengwk.kk-studio</groupId><artifactId>kk-studio-canvas-runtime</artifactId></dependency>\n    </dependencies>',
      ),
    )
    assert.throws(
      () =>
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        }),
      (error) => (error.stderr || '').includes('server/platform/runtime must not depend on kk-studio-canvas-runtime'),
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('module boundary guard rejects plugin imports outside the plugin SPI in isolation', () => {
  // Test intent: plugin sources may import only the platform plugin SPI and shared value types.
  const mirrorRoot = createRepositoryMirror()
  try {
    const mirrorPlugins = path.join(mirrorRoot, 'server/plugins')
    rmSync(mirrorPlugins, { recursive: true, force: true })
    cpSync(path.join(REPOSITORY_ROOT, 'server/plugins'), mirrorPlugins, {
      recursive: true,
      filter: (source) => path.basename(source) !== 'target',
    })
    const source = path.join(
      mirrorPlugins,
      'media/src/main/java/fun/fengwk/kkstudio/plugin/media/RuntimeLeak.java',
    )
    writeFileSync(
      source,
      'package fun.fengwk.kkstudio.plugin.media;\nimport fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;\nclass RuntimeLeak {}\n',
    )
    assert.throws(
      () =>
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        }),
      (error) =>
        (error.stderr || '').includes(
          'plugins may only import the platform plugin SPI, found fun.fengwk.kkstudio.harness.runtime.HarnessRuntime',
        ),
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('repository check rejects prohibited session artifacts with file and line number', () => {
  const mirrorRoot = createRepositoryMirror()
  try {
    const testFile = path.join(mirrorRoot, 'server/harness/test-session-artifact.txt')
    const badTermSlice = '本切片'
    const badTermBranch = 'Branch B'
    writeFileSync(
      testFile,
      `line 1\nline 2 with ${badTermSlice}\nline 3\nline 4 with ${badTermBranch}\n`,
    )
    assert.throws(
      () =>
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        }),
      (error) => {
        const stderr = error.stderr || ''
        const hasSliceHit = stderr.includes(
          `server/harness/test-session-artifact.txt:2: contains prohibited session artifact '${badTermSlice}'`,
        )
        const hasBranchHit = stderr.includes(
          `server/harness/test-session-artifact.txt:4: contains prohibited session artifact '${badTermBranch}'`,
        )
        return hasSliceHit && hasBranchHit
      },
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('platform layer guard rejects L1 or L2 importing a higher layer in isolation', () => {
  // Test intent: platform/runtime enforces unidirectional L3 -> L2 -> L1 imports; any upward
  // import from L1 (cluster/events/...) or L2 (account/catalog/settings/...) must fail closed.
  const mirrorRoot = createRepositoryMirror()
  try {
    const mirrorPlatform = path.join(mirrorRoot, 'server/platform')
    rmSync(mirrorPlatform, { recursive: true, force: true })
    cpSync(path.join(REPOSITORY_ROOT, 'server/platform'), mirrorPlatform, {
      recursive: true,
      filter: (source) => path.basename(source) !== 'target',
    })
    writeFileSync(
      path.join(
        mirrorPlatform,
        'runtime/src/main/java/fun/fengwk/kkstudio/platform/settings/LayerGuardProbe.java',
      ),
      'package fun.fengwk.kkstudio.platform.settings;\nimport fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;\nclass LayerGuardProbe {}\n',
    )
    assert.throws(
      () =>
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        }),
      (error) =>
        (error.stderr || '').includes(
          'platform layer violation L2 (settings) must not import L3 (orchestration)',
        ),
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('platform layer guard rejects L1 or L2 intra-layer cycles in isolation', () => {
  // Test intent: platform L1 and L2 packages must remain acyclic; adding account -> catalog
  // creates an L2 cycle (account -> catalog -> account) and must fail closed.
  const mirrorRoot = createRepositoryMirror()
  try {
    const mirrorPlatform = path.join(mirrorRoot, 'server/platform')
    rmSync(mirrorPlatform, { recursive: true, force: true })
    cpSync(path.join(REPOSITORY_ROOT, 'server/platform'), mirrorPlatform, {
      recursive: true,
      filter: (source) => path.basename(source) !== 'target',
    })
    writeFileSync(
      path.join(
        mirrorPlatform,
        'runtime/src/main/java/fun/fengwk/kkstudio/platform/account/CycleGuardProbe.java',
      ),
      'package fun.fengwk.kkstudio.platform.account;\nimport fun.fengwk.kkstudio.platform.catalog.provider.ProviderService;\nclass CycleGuardProbe {}\n',
    )
    assert.throws(
      () =>
        execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
          cwd: mirrorRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'pipe'],
        }),
      (error) =>
        (error.stderr || '').includes(
          'platform layer L2 intra-layer cycle detected:',
        ),
    )
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('documentation rejects session artifacts but permits historical names and fenced examples', () => {
  // The session artifact rule applies to prose while permitting fenced examples.
  const mirrorRoot = createRepositoryMirror()
  const relativePath = 'docs/server/common.md'
  const docPath = path.join(mirrorRoot, relativePath)
  const original = readFileSync(docPath, 'utf8')
  const slice = '本切片'
  const branch = 'Branch B'
  const workspace = 'workspace notes'
  const check = () =>
    execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
      cwd: mirrorRoot,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
    })
  try {
    writeFileSync(
      docPath,
      `${original}\nDATA_BIND technical-solution\n\n\`\`\`text\n${slice}\n${branch}\n${workspace}\n\`\`\`\n`,
    )
    assert.match(check(), /PASS docs/u)

    writeFileSync(docPath, `${original}\n${slice}\n${branch}\n${workspace}\n`)
    assert.throws(check, (error) => {
      const stderr = error.stderr || ''
      return (
        stderr.includes(`${relativePath}: contains prohibited session artifact '${slice}'`) &&
        stderr.includes(`${relativePath}: contains prohibited session artifact '${branch}'`) &&
        stderr.includes(`${relativePath}: contains prohibited session artifact 'Workspace NOTES'`)
      )
    })
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('docs DAG guard enforces 3-role recursive ownership, design isolation, spec acyclicity, and zero upward body links', () => {
  // Ensures arch -> direct children only, design -> spec only, spec -> spec acyclic DAG, and 100% reachability.
  const mirrorRoot = createRepositoryMirror()
  const check = () =>
    execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
      cwd: mirrorRoot,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
    })
  try {
    // 1. Spec <-> Spec cycle (work.md already links to common.md).
    const commonPath = path.join(mirrorRoot, 'docs/server/common.md')
    const commonOriginal = readFileSync(commonPath, 'utf8')
    writeFileSync(commonPath, `${commonOriginal}\n循环引用测试见 [Durable Work](work.md)。\n`)
    assert.throws(check, (error) => {
      const stderr = error.stderr || ''
      return stderr.includes('docs DAG cycle detected: docs/server/common.md <-> docs/server/work.md')
    })

    // 2. Upward body link from Spec -> Design.
    writeFileSync(commonPath, `${commonOriginal}\n向上引用测试见 [HTTP 边界](web/http-boundary.md)。\n`)
    assert.throws(check, (error) => {
      const stderr = error.stderr || ''
      return stderr.includes(
        'docs DAG violation: spec docs/server/common.md -> design docs/server/web/http-boundary.md',
      )
    })
    writeFileSync(commonPath, commonOriginal)

    // 3. Lateral Design -> Design jump.
    const httpPath = path.join(mirrorRoot, 'docs/server/web/http-boundary.md')
    const httpOriginal = readFileSync(httpPath, 'utf8')
    writeFileSync(httpPath, `${httpOriginal}\n平级测试见 [启动装配](lifecycle.md)。\n`)
    assert.throws(check, (error) => {
      const stderr = error.stderr || ''
      return stderr.includes(
        'docs DAG violation: design docs/server/web/http-boundary.md -> design docs/server/web/lifecycle.md',
      )
    })
    writeFileSync(httpPath, httpOriginal)

    // 4. Child Arch cross-module sibling link.
    const webRootPath = path.join(mirrorRoot, 'docs/server/web/README.md')
    const webRootOriginal = readFileSync(webRootPath, 'utf8')
    writeFileSync(webRootPath, `${webRootOriginal}\n跨模块测试见 [Platform](../platform/README.md)。\n`)
    assert.throws(check, (error) => {
      const stderr = error.stderr || ''
      return stderr.includes(
        'docs DAG violation: arch docs/server/web/README.md -> docs/server/platform/README.md',
      )
    })
    writeFileSync(webRootPath, webRootOriginal)

    // 5. Root Arch skipping past child Arch into subtree leaf.
    const systemPath = path.join(mirrorRoot, 'docs/system-design.md')
    const systemOriginal = readFileSync(systemPath, 'utf8')
    writeFileSync(systemPath, `${systemOriginal}\n跨层测试见 [Platform 数据模型](server/platform/data-model.md)。\n`)
    assert.throws(check, (error) => {
      const stderr = error.stderr || ''
      return stderr.includes(
        'docs DAG violation: arch docs/system-design.md -> docs/server/platform/data-model.md',
      )
    })
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})

test('schema column and reference description guards fail closed on drift or bare links', () => {
  // Ensures module data-model docs stay 1-to-1 with V1__schema.sql columns and ## 参考文档 never has bare links.
  const mirrorRoot = createRepositoryMirror()
  const check = () =>
    execFileSync('node', [CHECK_SCRIPT, '--root', mirrorRoot], {
      cwd: mirrorRoot,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
    })
  try {
    // 1. Renaming a column in a documented SQL table fails with both missing and unknown column diagnostics.
    const dataModelPath = path.join(mirrorRoot, 'docs/server/chat-space/data-model.md')
    const original = readFileSync(dataModelPath, 'utf8')
    const mutatedColumn = original.replace('| `tree_version` |', '| `tree_version_typo` |')
    assert.notEqual(mutatedColumn, original)
    writeFileSync(dataModelPath, mutatedColumn)
    assert.throws(check, (error) => {
      const stderr = error.stderr || ''
      return (
        stderr.includes("docs/server/chat-space/data-model.md: table 'chat_space' missing columns from V1__schema.sql: tree_version") &&
        stderr.includes("docs/server/chat-space/data-model.md: table 'chat_space' lists unknown columns not in V1__schema.sql: tree_version_typo")
      )
    })

    // 2. Removing the purpose description after a ## 参考文档 link fails closed.
    const bareRef = original.replace(/- \[Schema\]\(\.\.\/schema\.md\)：[^\n]+/u, '- [Schema](../schema.md)')
    assert.notEqual(bareRef, original)
    writeFileSync(dataModelPath, bareRef)
    assert.throws(check, (error) => {
      const stderr = error.stderr || ''
      return stderr.includes("docs/server/chat-space/data-model.md:") &&
        stderr.includes("reference entry must include a purpose description after '：'")
    })
  } finally {
    rmSync(mirrorRoot, { recursive: true, force: true })
  }
})
