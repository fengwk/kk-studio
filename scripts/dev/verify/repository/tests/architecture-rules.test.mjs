import assert from 'node:assert/strict'
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

const CHECK_SCRIPT = fileURLToPath(new URL('../check.mjs', import.meta.url))

function createRoot(files) {
  const root = mkdtempSync(path.join(tmpdir(), 'kk-architecture-rules-'))
  for (const [relativePath, content] of Object.entries(files)) {
    const absolutePath = path.join(root, relativePath)
    mkdirSync(path.dirname(absolutePath), { recursive: true })
    writeFileSync(absolutePath, content)
  }
  return root
}

function diagnostics(root) {
  const result = spawnSync(process.execPath, [CHECK_SCRIPT, '--root', root], {
    encoding: 'utf8',
  })
  assert.equal(result.error, undefined)
  return result.stderr
    .split('\n')
    .filter((line) => line.startsWith('- '))
    .map((line) => line.slice(2))
}

const environmentModule = 'example.test/custom/environment'

function environmentDiagnostics(files) {
  const root = createRoot({ 'environment/go.mod': `module ${environmentModule}\n`, ...files })
  try {
    return diagnostics(root).filter((message) => message.includes('Environment Go layering')).sort()
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
}

test('Environment Go layering rejects upward and L1 internal imports', () => {
  assert.deepEqual(environmentDiagnostics({
    'environment/internal/config/load.go': `package config
import (
  /* with
     alias */ _ "${environmentModule}/internal/coding/image"
)
`,
    'environment/internal/mux/cmd/mux-interop/main.go': `package main
import "${environmentModule}/internal/uuid"
`,
    'environment/internal/native/child/run.go': `package child
import _ "${environmentModule}/internal/native"
`,
  }), [
    `environment/internal/config/load.go:4: Environment Go layering: L2 (config) must not import L3 (coding): ${environmentModule}/internal/coding/image`,
    `environment/internal/mux/cmd/mux-interop/main.go:2: Environment Go layering: L1 (mux) must not import internal package ${environmentModule}/internal/uuid`,
    `environment/internal/native/child/run.go:2: Environment Go layering: L1 (native) must not import internal package ${environmentModule}/internal/native`,
  ])
})

test('Environment Go layering rejects unregistered internal packages and imports', () => {
  assert.deepEqual(environmentDiagnostics({
    'environment/internal/newpkg/child/file.go': 'package child\n',
    'environment/internal/runtime/run.go': `package runtime; import "${environmentModule}/internal/other"\n`,
  }), [
    'environment/internal/newpkg/child/file.go: Environment Go layering: unregistered internal package newpkg; update the layer map and docs/environment/README.md',
    `environment/internal/runtime/run.go:1: Environment Go layering: unregistered internal import ${environmentModule}/internal/other; update the layer map and docs/environment/README.md`,
  ])
})

test('Environment Go layering accepts downward and permitted same-layer imports', () => {
  assert.deepEqual(environmentDiagnostics({
    'environment/cmd/kk-cli/main.go': `package main
import "${environmentModule}/internal/transport"
`,
    'environment/internal/coding/image/read.go': `package image
import (
  "${environmentModule}/internal/transport"
  _ "${environmentModule}/internal/config"
  "example.test/other/internal/foreign"
  /* "${environmentModule}/internal/unknown" */
)
`,
    'environment/internal/mux/cmd/mux-interop/main.go': `package main
import "${environmentModule}/internal/mux"
`,
    'environment/internal/config/load_test.go': `package config_test
import "${environmentModule}/internal/coding"
`,
    'environment/internal/uuid/id.go': `package uuid
const example = \`
import "${environmentModule}/internal/config"
\`
`,
  }), [])
})

const schema = `
create table harness_thread (id uuid primary key);
create table durable_work (id uuid primary key);
create table canvas_node (id uuid primary key);
create table chat (id uuid primary key);
`

test('harness access guard rejects internal packages and restricted store ports', () => {
  // Test intent: business packages must not reach runtime internals or storage ports.
  const root = createRoot({
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/definition/HarnessLeak.java':
      `package fun.fengwk.kkstudio.platform.catalog.definition;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
class HarnessLeak {}
`,
  })
  try {
    const messages = diagnostics(root)
    assert.equal(
      messages.some((message) => message.includes('HarnessLeak.java:2: runtime internals')),
      true,
      'runtime internals must be rejected',
    )
    assert.equal(
      messages.some((message) =>
        message.includes('HarnessLeak.java:3: only platform engine adapters may use harness.spi.store'),
      ),
      true,
      'spi.store must be rejected in a business package',
    )
    assert.equal(
      messages.some((message) =>
        message.includes('HarnessLeak.java:4: Builtin storage port is limited'),
      ),
      true,
      'BuiltinStore must be limited to platform.harness.builtin',
    )
    assert.equal(
      messages.some((message) =>
        message.includes('HarnessLeak.java:5: Builtin storage contracts are limited'),
      ),
      true,
      'builtin.port.store value contracts must stay in platform.harness',
    )
    assert.equal(
      messages.some((message) =>
        message.includes('HarnessLeak.java:6: Builtin Driver internals are limited'),
      ),
      true,
      'builtin driver internals must be rejected',
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('harness access guard accepts public API and declared engine adapters', () => {
  // Test intent: the public Harness surface and the two storage adapter layers remain usable.
  const root = createRoot({
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/PublicApiProbe.java':
      `package fun.fengwk.kkstudio.platform.catalog;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
class PublicApiProbe { ThreadState state; }
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/StoreProbe.java':
      `package fun.fengwk.kkstudio.platform.harness.store;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
class StoreProbe { HarnessStore store; }
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/store/BuiltinProbe.java':
      `package fun.fengwk.kkstudio.platform.harness.builtin.store;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
class BuiltinProbe { BuiltinStore store; }
`,
  })
  try {
    const messages = diagnostics(root)
    assert.deepEqual(
      messages.filter((message) => message.includes('Harness boundary') || message.includes('harness.spi.store') || message.includes('Builtin')),
      [],
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('table ownership guard rejects cross-module SQL and accepts the owner table', () => {
  // Test intent: SQL is checked by the single table prefix map, not by file-local allowlists.
  const root = createRoot({
    'server/schema/src/main/resources/db/migration/V1__schema.sql': schema,
    'server/apps/chat/src/main/java/fun/fengwk/kkstudio/chat/ChatLeak.java':
      `package fun.fengwk.kkstudio.chat;
class ChatLeak {
  static final String SQL = """
      select * from harness_thread
      """;
}
`,
    'server/apps/chat/src/main/java/fun/fengwk/kkstudio/chat/ChatOwnTable.java':
      `package fun.fengwk.kkstudio.chat;
class ChatOwnTable {
  static final String SQL = """
      select * from chat
      """;
}
`,
  })
  try {
    const messages = diagnostics(root)
    assert.equal(
      messages.some((message) =>
        message.includes('ChatLeak.java:4: harness_thread is owned by'),
      ),
      true,
    )
    assert.equal(
      messages.some((message) => message.includes('ChatOwnTable.java')),
      false,
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('table ownership guard allows only work-dependent read-only durable_work access', () => {
  // Test intent: durable_work is the documented read-only exception for modules depending on work.
  const root = createRoot({
    'server/schema/src/main/resources/db/migration/V1__schema.sql': schema,
    'server/apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasWorkRead.java':
      `package fun.fengwk.kkstudio.canvas;
class CanvasWorkRead {
  static final String SQL = """
      select 1 from durable_work w join canvas_node n on n.id = w.target_id
      """;
}
`,
    'server/apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasWorkWrite.java':
      `package fun.fengwk.kkstudio.canvas;
class CanvasWorkWrite {
  static final String SQL = """
      update durable_work set available_at = statement_timestamp()
      """;
}
`,
    'server/apps/chat/src/main/java/fun/fengwk/kkstudio/chat/ChatWorkRead.java':
      `package fun.fengwk.kkstudio.chat;
class ChatWorkRead {
  static final String SQL = """
      select 1 from durable_work
      """;
}
`,
  })
  try {
    const messages = diagnostics(root)
    assert.equal(
      messages.some((message) => message.includes('CanvasWorkRead.java')),
      false,
    )
    assert.equal(
      messages.some((message) =>
        message.includes('CanvasWorkWrite.java:4: durable_work is owned by'),
      ),
      true,
    )
    assert.equal(
      messages.some((message) => message.includes('ChatWorkRead.java:4: durable_work is owned by')),
      true,
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('work SQL may not read any platform table', () => {
  // The old scan skipped work entirely, so none of these cross-table violations were reported.
  const dir = 'server/work/src/main/java/fun/fengwk/kkstudio/work'
  const root = createRoot({
    'server/schema/src/main/resources/db/migration/V1__schema.sql': `${schema}\ncreate table environment_connection (id uuid);`,
    [`${dir}/DurableWorkStore.java`]: `class DurableWorkStore {
  String affinity = "select 1 from environment_connection ec where exists (select 1 from environment e join studio_user u on u.id = e.owner_user_id where e.id = ec.environment_id)";
  String write = "delete from environment_connection where id = ?";
  String unrelated = "select 1 from harness_thread";
  String ownerWrite = "update studio_user set disabled_at = now()";
  String envWrite = "delete from environment where id = ?";
}`,
    [`${dir}/OtherStore.java`]: `class OtherStore {
  String read = "select 1 from environment_connection";
}`,
  })
  try {
    const messages = diagnostics(root).filter((message) => message.startsWith(dir))
    assert.deepEqual(messages.map((message) => message.slice(dir.length + 1).split(' is owned by')[0]).sort(), [
      'DurableWorkStore.java:2: environment',
      'DurableWorkStore.java:2: environment_connection',
      'DurableWorkStore.java:2: studio_user',
      'DurableWorkStore.java:3: environment_connection',
      'DurableWorkStore.java:4: harness_thread',
      'DurableWorkStore.java:5: studio_user',
      'DurableWorkStore.java:6: environment',
      'OtherStore.java:2: environment_connection',
    ])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('architecture guard rejects Redis configuration', () => {
  // Test intent: Redis configuration remains outside the platform composition.
  const root = createRoot({
    'server/web/src/main/resources/application.yml': 'redis:\n  url: redis://localhost:6379\n',
  })
  try {
    const messages = diagnostics(root)
    assert.equal(
      messages.some((message) => message.includes('application.yml:2: Redis configuration must be absent')),
      true,
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('architecture guard rejects LangChain4j dependencies and production imports', () => {
  // Test intent: repository forbids LangChain4j in POM dependencies and production imports.
  const root = createRoot({
    'server/platform/runtime/pom.xml':
      '<project><dependencies><dependency><groupId>dev.langchain4j</groupId><artifactId>langchain4j-core</artifactId></dependency></dependencies></project>\n',
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/LangChainLeak.java':
      'package fun.fengwk.kkstudio.platform.catalog;\nimport dev.langchain4j.model.chat.ChatLanguageModel;\nclass LangChainLeak {}\n',
  })
  try {
    const messages = diagnostics(root)
    assert.equal(
      messages.some((message) =>
        message.includes('server/platform/runtime/pom.xml:1: LangChain4j dependency must be absent'),
      ),
      true,
      'LangChain4j dependency in pom.xml must be rejected',
    )
    assert.equal(
      messages.some((message) =>
        message.includes(
          'LangChainLeak.java:2: production sources must not import LangChain4j',
        ),
      ),
      true,
      'LangChain4j import in production java must be rejected',
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})
