import assert from 'node:assert/strict'
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

const CHECK_SCRIPT = fileURLToPath(new URL('../check.mjs', import.meta.url))

function createRoot(files) {
  const root = mkdtempSync(path.join(tmpdir(), 'kk-package-cycles-'))
  for (const [relativePath, content] of Object.entries(files)) {
    const absolutePath = path.join(root, relativePath)
    mkdirSync(path.dirname(absolutePath), { recursive: true })
    writeFileSync(absolutePath, content)
  }
  return root
}

function cycleDiagnostics(root) {
  const result = spawnSync(process.execPath, [CHECK_SCRIPT, '--root', root], {
    encoding: 'utf8',
  })
  assert.equal(result.error, undefined)
  return result.stderr
    .split('\n')
    .filter((line) => line.startsWith('- '))
    .map((line) => line.slice(2))
    .filter((message) => message.startsWith('production package cycle detected'))
}

const PREFIX = 'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness'

test('package cycle gate accepts acyclic production packages', () => {
  const root = createRoot({
    [`${PREFIX}/api/First.java`]: `package fun.fengwk.kkstudio.harness.api;
import fun.fengwk.kkstudio.harness.tool.Helper;
class First { Helper helper; }
`,
    [`${PREFIX}/tool/Helper.java`]: `package fun.fengwk.kkstudio.harness.tool;
import java.util.List;
class Helper { List<String> values; }
`,
  })
  try {
    assert.deepEqual(cycleDiagnostics(root), [])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('package cycle gate rejects a direct two-package cycle with class references', () => {
  const root = createRoot({
    [`${PREFIX}/alpha/Alpha.java`]: `package fun.fengwk.kkstudio.harness.alpha;
import fun.fengwk.kkstudio.harness.beta.Beta.Node;
class Alpha { Node node; }
`,
    [`${PREFIX}/beta/Beta.java`]: `package fun.fengwk.kkstudio.harness.beta;
import fun.fengwk.kkstudio.harness.alpha.Alpha;
class Beta { class Node {} Alpha alpha; }
`,
  })
  try {
    assert.deepEqual(cycleDiagnostics(root), [
      'production package cycle detected (2 packages): fun.fengwk.kkstudio.harness.alpha <-> fun.fengwk.kkstudio.harness.beta; ' +
        'references: fun.fengwk.kkstudio.harness.alpha: Alpha -> Beta.Node (-> fun.fengwk.kkstudio.harness.beta); ' +
        'fun.fengwk.kkstudio.harness.beta: Beta -> Alpha (-> fun.fengwk.kkstudio.harness.alpha)',
    ])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('package cycle gate rejects a three-package cycle across modules', () => {
  const root = createRoot({
    'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/one/One.java': `package fun.fengwk.kkstudio.harness.one;
import fun.fengwk.kkstudio.harness.two.Two;
class One { Two two; }
`,
    'server/harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/two/Two.java': `package fun.fengwk.kkstudio.harness.two;
import fun.fengwk.kkstudio.harness.three.Three;
class Two { Three three; }
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/harness/three/Three.java': `package fun.fengwk.kkstudio.harness.three;
import fun.fengwk.kkstudio.harness.one.One;
class Three { One one; }
`,
  })
  try {
    const messages = cycleDiagnostics(root)
    assert.equal(messages.length, 1)
    assert.match(
      messages[0],
      /production package cycle detected \(3 packages\): fun\.fengwk\.kkstudio\.harness\.one <-> fun\.fengwk\.kkstudio\.harness\.three <-> fun\.fengwk\.kkstudio\.harness\.two; references: .*fun\.fengwk\.kkstudio\.harness\.one: One -> Two/,
    )
    assert.match(messages[0], /fun\.fengwk\.kkstudio\.harness\.two: Two -> Three/)
    assert.match(messages[0], /fun\.fengwk\.kkstudio\.harness\.three: Three -> One/)
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('package cycle gate rejects a cycle formed only by static imports', () => {
  const root = createRoot({
    [`${PREFIX}/gamma/Gamma.java`]: `package fun.fengwk.kkstudio.harness.gamma;
import static fun.fengwk.kkstudio.harness.delta.Delta.CONSTANT;
class Gamma { int value = CONSTANT; }
`,
    [`${PREFIX}/delta/Delta.java`]: `package fun.fengwk.kkstudio.harness.delta;
import static fun.fengwk.kkstudio.harness.gamma.Gamma.VALUE;
class Delta {
  static final int CONSTANT = 1;
  int value = VALUE;
}
`,
  })
  try {
    assert.deepEqual(cycleDiagnostics(root), [
      'production package cycle detected (2 packages): fun.fengwk.kkstudio.harness.delta <-> fun.fengwk.kkstudio.harness.gamma; ' +
        'references: fun.fengwk.kkstudio.harness.delta: Delta -> Gamma.VALUE (-> fun.fengwk.kkstudio.harness.gamma); ' +
        'fun.fengwk.kkstudio.harness.gamma: Gamma -> Delta.CONSTANT (-> fun.fengwk.kkstudio.harness.delta)',
    ])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})
