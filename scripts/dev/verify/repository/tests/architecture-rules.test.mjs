import assert from 'node:assert/strict'
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { javaStringLiterals, stripJavaCommentsAndLiterals } from '../rules/support/java.mjs'
import { tableOwner } from '../rules/tables.mjs'

test('table ownership follows domain boundaries, not partial words', () => {
  const studio = 'server/studio/src/main/java/fun/fengwk/kkstudio/studio'
  const platform = 'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform'
  for (const table of ['space', 'space_member', 'schedule', 'schedule_creation', 'schedule_run', 'workbench_tab']) {
    assert.equal(tableOwner(table), studio, table)
  }
  assert.equal(tableOwner('spaceship'), undefined)
  assert.equal(tableOwner('agent_share'), `${platform}/catalog/definition`)
  assert.equal(tableOwner('skill_package'), `${platform}/catalog/skill`)
  for (const table of ['environment_share', 'environment_skill_package', 'mcp_server']) {
    assert.equal(tableOwner(table), `${platform}/environment`, table)
  }
})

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

test('HTTP and execution entry points delegate persistence and transaction boundaries', () => {
  const app = 'server/studio/src/main/java/example'
  const platform = 'server/platform/runtime/src/main/java/example'
  const root = createRoot({
    [`${app}/Members.java`]: `@RestController class Members {
      @Transactional(readOnly = true) void list() {}
    }`,
    [`${app}/Commands.java`]: `import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;
      class Commands { Operation create(PlatformTransactionManager manager) { return null; } }`,
    [`${platform}/Lookup.java`]: `class Lookup implements ExecutionOperations.Operation {
      String sql = "select id " + /* projection */ "from agent";
    }`,
    [`${platform}/Send.java`]: 'class Send extends ExecutionThreadOperation { JdbcClient jdbc; }',
    [`${app}/Start.java`]: `class Start extends ChatSpaceDelegationOperation {
      String sql = """
          insert into jobs (id) values (?)
          """;
    }`,
    [`${app}/Factory.java`]: `class Factory {
      Object operation = new ExecutionOperations.Operation() { TransactionTemplate tx; };
    }`,
    [`${app}/Sql.java`]: `import java.sql.PreparedStatement;
      @org.springframework.stereotype.Controller class Sql { PreparedStatement stmt; }`,
    [`${platform}/Http.java`]: `@org.springframework.web.bind.annotation.RestController
      class Http { DataSource data; }`,
    [`${app}/Registry.java`]: `class Registry {
      List<ExecutionOperations.Operation> operations;
      @Transactional void refresh() {}
    }`,
    [`${app}/Reader.java`]: `import example.EnvironmentRepository;
      class Reader implements ExecutionOperations.Operation { EnvironmentRepository environments; }`,
    [`${platform}/Writer.java`]: '@RestController class Writer { SessionLedger sessions; }',
    [`${platform}/Allowed.java`]: `import example.PluginTransferLedger.Receipt;
    @Controller class Allowed {
      // @Transactional belongs on the service, not here.
      String label = "JdbcClient";
    }`,
    [`${app}/Service.java`]: `@Transactional class Service {
      JdbcClient jdbc; String sql = "select id from example";
      String note = "@RestController implements ExecutionOperations.Operation";
    }`,
    'server/web/src/test/java/example/Fake.java': '@RestController class Fake { JdbcClient jdbc; }',
  })
  try {
    const errors = diagnostics(root).filter(line => line.includes('protocol adapters'))
    const persistence = 'protocol adapters must delegate JDBC and transactions to application services'
    const store = 'protocol adapters must not depend directly on repositories or ledgers'
    assert.deepEqual(errors.sort(), [
      `${app}/Reader.java:1: ${store}`,
      `${platform}/Writer.java:1: ${store}`,
      `${app}/Members.java:2: ${persistence}`,
      `${app}/Commands.java:2: ${persistence}`,
      `${platform}/Lookup.java:2: protocol adapters must not contain business SQL`,
      `${platform}/Send.java:1: ${persistence}`,
      `${app}/Start.java:3: protocol adapters must not contain business SQL`,
      `${app}/Factory.java:2: ${persistence}`,
      `${app}/Sql.java:1: ${persistence}`,
      `${platform}/Http.java:2: ${persistence}`,
    ].sort())
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('Studio and IDE reject peer dependencies even in test scope', () => {
  const root = createRoot({
    'server/studio/pom.xml': mavenPom('product', mavenDependencies('ide').replace('</dependency>', '<scope>test</scope></dependency>')),
    'server/ide/pom.xml': mavenPom('ide', mavenDependencies('product').replace('</dependency>', '<scope>test</scope></dependency>')),
  })
  try {
    const messages = diagnostics(root)
    assert.ok(messages.includes('server/studio/pom.xml: server/studio must not depend on kk-studio-ide'))
    assert.ok(messages.includes('server/ide/pom.xml: server/ide must not depend on kk-studio-product'))
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

const mavenGroup = 'fun.fengwk.kk-studio'
const mavenArtifact = (name) => `<artifactId>kk-studio-${name}</artifactId>`
const mavenParent = (name, relativePath = '') =>
  `<parent><groupId>${mavenGroup}</groupId>${mavenArtifact(name)}<version>1.0.0</version>${relativePath}</parent>`
const mavenDependencies = (...names) => `<dependencies>${names.map((name) =>
  `<dependency><groupId>${mavenGroup}</groupId>${mavenArtifact(name)}</dependency>`).join('')}</dependencies>`
const mavenPom = (name, content) => `<project><modelVersion>4.0.0</modelVersion>${mavenArtifact(name)}${content}</project>`

test('Maven boundary checks project/profile declarations and declared parents, not management, plugin or aggregation edges', () => {
  const root = createRoot({
    'server/pom.xml': mavenPom('parent', `<groupId>${mavenGroup}</groupId><version>1.0.0</version><packaging>pom</packaging>
      <dependencyManagement>${mavenDependencies('harness-runtime')}</dependencyManagement>
      <profiles><profile><id>inherited</id>${mavenDependencies('common', 'schema', 'harness-model')}</profile></profiles>`),
    'server/studio/pom.xml': mavenPom('product', mavenParent('parent', '<relativePath>../pom.xml</relativePath>')),
    'server/web/pom.xml': mavenPom('web', mavenParent('parent')),
    'server/web/src/main/java/example/Marker.java': 'package example; class Marker {}',
    'server/plugins/pom.xml': mavenPom('plugins', `${mavenParent('parent')}<packaging>pom</packaging>${mavenDependencies('mux')}`),
    'server/plugins/opencli/pom.xml': mavenPom('plugin-opencli', `${mavenParent('plugins')}
      <build><plugins><plugin><artifactId>example-plugin</artifactId>${mavenDependencies('ide')}</plugin></plugins></build>
      ${mavenDependencies('platform-runtime')}
      <profiles><profile><id>one</id>${mavenDependencies('platform-daemon-server')}</profile>
      <profile><id>two</id>${mavenDependencies('work')}</profile></profiles>`),
  })
  try {
    const messages = diagnostics(root)
    assert.deepEqual(messages.filter((message) => message.includes('server/plugins/opencli must not depend on')), [
      'server/plugins/opencli/pom.xml: server/plugins/opencli must not depend on kk-studio-platform-runtime',
      'server/plugins/opencli/pom.xml: server/plugins/opencli must not depend on kk-studio-platform-daemon-server',
      'server/plugins/opencli/pom.xml: server/plugins/opencli must not depend on kk-studio-work',
      'server/plugins/pom.xml: server/plugins/opencli must not depend on kk-studio-mux',
      'server/pom.xml: server/plugins/opencli must not depend on kk-studio-schema',
      'server/pom.xml: server/plugins/opencli must not depend on kk-studio-harness-model',
    ])
    assert.deepEqual(messages.filter((message) => message.includes('server/studio must not depend on')), [
      'server/pom.xml: server/studio must not depend on kk-studio-schema',
      'server/pom.xml: server/studio must not depend on kk-studio-harness-model',
    ])
    assert.ok(messages.includes('server/pom.xml: kk-studio-schema must use runtime scope for server/web'))
    assert.ok(messages.includes('server/pom.xml: web dependency kk-studio-common is forbidden in any scope'))
    assert.ok(messages.includes('server/web/pom.xml: composition root must declare direct dependency kk-studio-harness-model'))
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('web controller processor boundary follows RestController outside the controller directory', () => {
  const daemon = 'server/web/src/main/java/fun/fengwk/kkstudio/web/daemon'
  const processor = 'fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor'
  const root = createRoot({
    [`${daemon}/Archive.java`]: `package fun.fengwk.kkstudio.web.daemon;
import ${processor};
import org.springframework.web.bind.annotation.RestController;
@RestController
class Archive {}`,
    [`${daemon}/ArchiveConfiguration.java`]: `package fun.fengwk.kkstudio.web.daemon;
import ${processor};
// @RestController
class ArchiveConfiguration { String annotation = "@RestController"; }`,
  })
  try {
    assert.deepEqual(diagnostics(root).filter((message) => message.includes('controllers must not depend on')), [
      `${daemon}/Archive.java:2: controllers must not depend on Harness runtime processors`,
    ])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('Java string extraction skips comments and characters and keeps escaped text block delimiters', () => {
  const source = String.raw`char quote = '"', apostrophe = '\'';
// "not a string
/* """ not a block */
String query = """
    escaped \""" delimiter
    second line
    """;
String next = "ordinary \"string\"";`.replaceAll('\n', '\r\n')
  const literals = javaStringLiterals(source)
  assert.deepEqual(literals.map(({ text, line }) => [text, line]), [
    [String.raw`    escaped \""" delimiter` + '\r\n    second line\r\n    ', 5],
    [String.raw`ordinary \"string\"`, 8],
  ])
  const code = stripJavaCommentsAndLiterals(source)
  assert.equal(code.length, source.length)
  assert.ok(code.slice(literals[0].start, literals[0].end).trim() === '')
  assert.ok(code.split('\r\n')[7].startsWith('String next = '))
})

test('web SQL gate checks literals and adjacent concatenation, not comments or unrelated strings', () => {
  const web = 'server/web/src/main/java/example'
  const root = createRoot({
    [`${web}/TextBlock.java`]: `class TextBlock {
  String query = """
      select *
        from example_item
      """;
}`,
    [`${web}/Joined.java`]: `class Joined {
  String query = "delete "
      + /* match only the concatenation */ "from example_item";
}`,
    [`${web}/Ordinary.java`]: `class Ordinary {
  String query = "insert into example_item values (1)";
}`,
    [`${web}/Comment.java`]: `class Comment {
  // String sample = "update example_item set enabled = true";
}`,
    [`${web}/NoSql.java`]: `class NoSql {
  String action = "Select an item";
  String origin = "choose from favorites";
}`,
  })
  try {
    assert.deepEqual(diagnostics(root).filter((message) => message.includes('contains direct business SQL query')), [
      `${web}/Joined.java:2: contains direct business SQL query`,
      `${web}/Ordinary.java:2: contains direct business SQL query`,
      `${web}/TextBlock.java:3: contains direct business SQL query`,
    ])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('links cover both Environment README surfaces and report a docs link once', () => {
  const files = ['environment/README.md', 'environment/localagent-bridge/README.md', 'docs/dev/README.md']
  const root = createRoot(Object.fromEntries(files.map((file) => [file, '# Example\n\n[missing](./missing.md)\n'])))
  try {
    assert.deepEqual(diagnostics(root).filter((message) => message.includes('broken relative link')).sort(),
      files.map((file) => `${file}: broken relative link ./missing.md`).sort())
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

const environmentModule = 'example.test/custom/environment'

function environmentDiagnostics(files) {
  const root = createRoot({ 'environment/go.mod': `module ${environmentModule}\n`, ...files })
  try {
    return diagnostics(root).filter((message) => message.includes('Environment Go layering')).sort()
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
}

test('virtual thread wait/notify gate rejects Object waits and notifies in server production code', () => {
  const root = createRoot({
    'server/web/src/main/java/example/WaitUser.java': `package example;
class WaitUser {
  void run(Object monitor) throws Exception {
    monitor.wait();
    monitor.notify();
    monitor.notifyAll();
  }
}
`,
    'server/harness/runtime/src/main/java/example/HarnessWait.java': `package example;
class HarnessWait {
  void run() throws Exception {
    wait();
  }
}
`,
  })
  try {
    const messages = diagnostics(root).filter(
      (message) => message.includes('WaitUser.java') || message.includes('HarnessWait.java'),
    )
    assert.deepEqual(messages, [
      'server/harness/runtime/src/main/java/example/HarnessWait.java:4: Object.wait is forbidden in server production code; use ReentrantLock/Condition',
      'server/web/src/main/java/example/WaitUser.java:4: Object.wait is forbidden in server production code; use ReentrantLock/Condition',
      'server/web/src/main/java/example/WaitUser.java:5: Object.notify is forbidden in server production code; use ReentrantLock/Condition',
      'server/web/src/main/java/example/WaitUser.java:6: Object.notifyAll is forbidden in server production code; use ReentrantLock/Condition',
    ])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('virtual thread wait/notify gate accepts Condition.await, Process.waitFor, strings and comments', () => {
  const root = createRoot({
    'server/web/src/main/java/example/SafeWait.java': `package example;
class SafeWait {
  void run(Condition condition, Process process) throws Exception {
    condition.await();
    process.waitFor();
    String text = "monitor.wait();";
    char c = 'w';
    // monitor.notifyAll();
    /* monitor.wait(); */
    String block = """
        monitor.notify();
        """;
  }
}
`,
  })
  try {
    const messages = diagnostics(root).filter((message) => message.includes('SafeWait.java'))
    assert.deepEqual(messages, [])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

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
create table durable_work (target_kind text, target_id uuid, available_at timestamptz, primary key (target_kind, target_id));
create table space_session (session_id uuid primary key);
create table space (id uuid primary key);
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
    'server/ide/src/main/java/fun/fengwk/kkstudio/ide/browser/IdeLeak.java':
      `package fun.fengwk.kkstudio.ide.browser;
class IdeLeak {
  static final String SQL = """
      select * from harness_thread
      """;
}
`,
    'server/studio/src/main/java/fun/fengwk/kkstudio/studio/ChatOwnTable.java':
      `package fun.fengwk.kkstudio.studio;
class ChatOwnTable {
  static final String SQL = """
      select * from space
      """;
}
`,
  })
  try {
    const messages = diagnostics(root)
    assert.equal(
      messages.some((message) =>
        message.includes('IdeLeak.java:4: harness_thread is owned by'),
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

test('table ownership includes every production module, but not test fixtures', () => {
  const root = createRoot({
    'server/schema/src/main/resources/db/migration/V1__schema.sql': `${schema}create table local_execution (id uuid primary key);`,
    'server/harness/runtime/src/main/java/example/Driver.java':
      'class Driver { String sql = "select * from local_execution"; }',
    'server/common/src/main/java/example/Helper.java':
      'class Helper { String sql = "delete from harness_thread"; }',
    'server/mux/src/test/java/example/Fixture.java':
      'class Fixture { String sql = "delete from harness_thread"; }',
  })
  try {
    const violations = diagnostics(root).filter(message => message.includes(' is owned by '))
    assert.deepEqual(violations.map(message => message.split(' is owned by ')[0]).sort(), [
      'server/common/src/main/java/example/Helper.java:1: harness_thread',
      'server/harness/runtime/src/main/java/example/Driver.java:1: local_execution',
    ])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('table ownership guard restricts durable_work direct reads to Platform L3 read models', () => {
  // Test intent: only Platform L3 read models may join durable_work directly; L2/products must use the work read contract.
  const platformDir = 'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform'
  const root = createRoot({
    'server/schema/src/main/resources/db/migration/V1__schema.sql': schema,
    [`${platformDir}/harness/store/PlatformWorkRead.java`]:
      `package fun.fengwk.kkstudio.platform.harness.store;
class PlatformWorkRead {
  static final String SQL = "select 1 from durable_work";
}
`,
    [`${platformDir}/environment/EnvironmentWorkRead.java`]:
      `package fun.fengwk.kkstudio.platform.environment;
class EnvironmentWorkRead {
  static final String SQL = "select exists (select 1 from durable_work where route_key = :id)";
}
`,
    'server/studio/src/main/java/fun/fengwk/kkstudio/studio/infra/postgresql/ChatSpaceWorkRead.java':
      `package fun.fengwk.kkstudio.studio.infra.postgresql;
class ChatSpaceWorkRead {
  static final String SQL = """
      select 1 from durable_work w join space_session s on s.session_id = w.target_id
      """;
}
`,
    'server/studio/src/main/java/fun/fengwk/kkstudio/studio/ChatSpaceWorkWrite.java':
      `package fun.fengwk.kkstudio.studio;
class ChatSpaceWorkWrite {
  static final String SQL = """
      update durable_work set available_at = statement_timestamp()
      """;
}
`,
    'server/ide/src/main/java/fun/fengwk/kkstudio/ide/browser/IdeWorkRead.java':
      `package fun.fengwk.kkstudio.ide.browser;
class IdeWorkRead {
  static final String SQL = """
      select 1 from durable_work
      """;
}
`,
  })
  try {
    const messages = diagnostics(root)
    assert.equal(
      messages.some((message) => message.includes('PlatformWorkRead.java')),
      false,
      'Platform L3 harness read model may join durable_work',
    )
    assert.equal(
      messages.some((message) =>
        message.includes('EnvironmentWorkRead.java:3: durable_work is owned by'),
      ),
      true,
      'Platform L2 must use the centralized work read contract instead of reading durable_work',
    )
    assert.equal(
      messages.some((message) => message.includes('ChatSpaceWorkRead.java')),
      true,
      'work-dependent products must not read durable_work directly even for domain joins',
    )
    assert.equal(
      messages.some((message) =>
        message.includes('ChatSpaceWorkWrite.java:4: durable_work is owned by'),
      ),
      true,
    )
    assert.equal(
      messages.some((message) => message.includes('IdeWorkRead.java:4: durable_work is owned by')),
      true,
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('harness core identifies builtin tools without importing their implementations', () => {
  const core = 'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness'
  const imported = 'fun.fengwk.kkstudio.harness.tool.builtin.environment.FileTool'
  const root = createRoot({
    [`${core}/spi/driver/BuiltinLeak.java`]: `package fun.fengwk.kkstudio.harness.spi.driver;
import ${imported};
class BuiltinLeak {}
`,
    [`${core}/tool/builtin/BuiltinOwner.java`]: `package fun.fengwk.kkstudio.harness.tool.builtin;
import ${imported};
class BuiltinOwner {}
`,
  })
  try {
    const messages = diagnostics(root)
    assert.equal(
      messages.includes(
        `${core}/spi/driver/BuiltinLeak.java: Harness core must not import builtin tool implementations (${imported})`,
      ),
      true,
    )
    assert.equal(
      messages.some((message) => message.includes('BuiltinOwner.java')),
      false,
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('driver history guard keeps product prompts in platform and model policy out of VisibleHistory', () => {
  const root = createRoot({
    'server/harness/runtime/src/main/resources/fun/fengwk/kkstudio/harness/prompts/system/2-collaboration.md':
      'stale product prompt',
    'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/prompt/Prompts.java': `package fun.fengwk.kkstudio.harness.prompt;
class Prompts { String path = "3-kk-cli.md"; }
`,
    'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/history/VisibleHistory.java':
      `package fun.fengwk.kkstudio.harness.runtime.history;
class VisibleHistory {
  boolean modelGroup;
  String field = "modelId";
}
`,
  })
  try {
    const messages = diagnostics(root).filter(
      (message) =>
        message.includes('product prompt') ||
        message.includes('VisibleHistory must consume Driver whitelists'),
    )
    assert.equal(messages.length, 4, messages.join('\n'))
    assert.equal(
      messages.some((message) => message.includes('2-collaboration.md: product prompt templates')),
      true,
    )
    assert.equal(
      messages.some((message) => message.includes('product prompt templates must be assembled by platform (3-kk-cli.md)')),
      true,
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('harness platform layering keeps orchestration and interaction behind HTTP and access above store', () => {
  const root = createRoot({
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/local/LocalLeak.java': `package fun.fengwk.kkstudio.platform.harness.local;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.platform.interaction.InteractionQueryService;
class LocalLeak {}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/http/HttpProbe.java': `package fun.fengwk.kkstudio.platform.harness.http;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.platform.interaction.InteractionQueryService;
class HttpProbe {}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/access/AccessLeak.java': `package fun.fengwk.kkstudio.platform.harness.access;
import fun.fengwk.kkstudio.platform.harness.store.LiveJobThreads;
class AccessLeak {}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/StoreProbe.java': `package fun.fengwk.kkstudio.platform.harness.store;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
class StoreProbe {}
`,
  })
  try {
    const messages = diagnostics(root)
    assert.equal(
      messages.includes(
        'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/local/LocalLeak.java:2: platform.harness.* except platform.harness.http must not import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs',
      ),
      true,
    )
    assert.equal(
      messages.includes(
        'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/local/LocalLeak.java:3: platform.harness.* except platform.harness.http must not import fun.fengwk.kkstudio.platform.interaction.InteractionQueryService',
      ),
      true,
    )
    assert.equal(
      messages.includes(
        'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/access/AccessLeak.java:2: platform.harness.access must not import fun.fengwk.kkstudio.platform.harness.store.LiveJobThreads',
      ),
      true,
    )
    assert.equal(
      messages.some((message) => message.includes('HttpProbe.java') || message.includes('StoreProbe.java')),
      false,
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('private tables reject cross-package reads while owners keep access', () => {
  const root = createRoot({
    'server/schema/src/main/resources/db/migration/V1__schema.sql': `
create table builtin_model_invocation (id uuid primary key);
create table local_execution (id uuid primary key);
create table user_login_session (token_hash char(64) primary key);
create table harness_thread (id uuid primary key);
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/store/OwnerPrivateRead.java': `package fun.fengwk.kkstudio.platform.harness.builtin.store;
class OwnerPrivateRead {
  static final String SQL = "select * from builtin_model_invocation";
  static final String WRITE = "update builtin_model_invocation set status = 'RUNNING'";
}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/local/OwnerPrivateRead.java': `package fun.fengwk.kkstudio.platform.harness.local;
class OwnerPrivateRead {
  static final String SQL = "select * from local_execution";
}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/account/OwnerLoginRead.java': `package fun.fengwk.kkstudio.platform.account;
class OwnerLoginRead {
  static final String SQL = "select token_hash from user_login_session";
}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/BuiltinPrivateLeak.java': `package fun.fengwk.kkstudio.platform.harness.store;
class BuiltinPrivateLeak {
  static final String SQL = "select * from builtin_model_invocation";
}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/LocalPrivateLeak.java': `package fun.fengwk.kkstudio.platform.harness.store;
class LocalPrivateLeak {
  static final String SQL = "select * from local_execution";
}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/model/LoginPrivateLeak.java': `package fun.fengwk.kkstudio.platform.catalog.model;
class LoginPrivateLeak {
  static final String SQL = "select token_hash from user_login_session";
}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/local/BuiltinPrivateWriteLeak.java': `package fun.fengwk.kkstudio.platform.harness.local;
class BuiltinPrivateWriteLeak {
  static final String SQL = "delete from builtin_model_invocation";
}
`,
  })
  try {
    const messages = diagnostics(root)
    const owner = 'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform'
    assert.equal(
      messages.includes(
        `${owner}/harness/store/BuiltinPrivateLeak.java:3: builtin_model_invocation is owned by ${owner}/harness/builtin/store and cannot be used here (from)`,
      ),
      true,
      'builtin private table must reject cross-package read even from a higher layer',
    )
    assert.equal(
      messages.includes(
        `${owner}/harness/store/LocalPrivateLeak.java:3: local_execution is owned by ${owner}/harness/local and cannot be used here (from)`,
      ),
      true,
      'local private table must reject cross-package read',
    )
    assert.equal(
      messages.includes(
        `${owner}/catalog/model/LoginPrivateLeak.java:3: user_login_session is owned by ${owner}/account and cannot be used here (from)`,
      ),
      true,
      'user_login_session must reject cross-package read',
    )
    assert.equal(
      messages.includes(
        `${owner}/harness/local/BuiltinPrivateWriteLeak.java:3: builtin_model_invocation is owned by ${owner}/harness/builtin/store and cannot be used here (delete from)`,
      ),
      true,
      'private table write outside owner must reject',
    )
    assert.equal(
      messages.some(
        (message) =>
          message.includes('OwnerPrivateRead.java') ||
          message.includes('OwnerLoginRead.java'),
      ),
      false,
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('table reads follow platform layering while writes stay inside the owner', () => {
  const root = createRoot({
    'server/schema/src/main/resources/db/migration/V1__schema.sql': `
create table user_account (id uuid primary key);
create table environment (id uuid primary key);
create table provider (id uuid primary key);
create table skill (id uuid primary key);
create table agent (id uuid primary key);
create table harness_thread (id uuid primary key);
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/ClusterReadsEnvironment.java': `package fun.fengwk.kkstudio.platform.cluster;
class ClusterReadsEnvironment {
  static final String SQL = "select 1 from environment";
}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/model/ModelReadsSkill.java': `package fun.fengwk.kkstudio.platform.catalog.model;
class ModelReadsSkill {
  static final String SQL = "select 1 from skill";
}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/access/AccessReadsAccount.java': `package fun.fengwk.kkstudio.platform.harness.access;
class AccessReadsAccount {
  static final String SQL = "select 1 from user_account";
}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/access/AccessReadsThread.java': `package fun.fengwk.kkstudio.platform.harness.access;
class AccessReadsThread {
  static final String SQL = "select 1 from harness_thread";
}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/model/ModelWritesSkill.java': `package fun.fengwk.kkstudio.platform.catalog.model;
class ModelWritesSkill {
  static final String SQL = "update skill set name = 'x'";
}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/access/AccessWritesEnvironment.java': `package fun.fengwk.kkstudio.platform.harness.access;
class AccessWritesEnvironment {
  static final String SQL = "insert into environment (id) values (:id)";
}
`,
    'server/studio/src/main/java/fun/fengwk/kkstudio/studio/infra/postgresql/ChatSpaceReadsHarness.java': `package fun.fengwk.kkstudio.studio.infra.postgresql;
class ChatSpaceReadsHarness {
  static final String SQL = "select 1 from harness_thread";
}
`,
  })
  try {
    const messages = diagnostics(root)
    const owner = 'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform'
    assert.equal(
      messages.includes(
        `${owner}/cluster/ClusterReadsEnvironment.java:3: environment is owned by ${owner}/environment and cannot be used here (from)`,
      ),
      true,
      'lower layer must not read a higher-layer table',
    )
    assert.equal(
      messages.some(
        (message) =>
          message.includes('ModelReadsSkill.java') ||
          message.includes('AccessReadsAccount.java') ||
          message.includes('AccessReadsThread.java'),
      ),
      false,
      'same-layer and higher-layer reads must be allowed',
    )
    assert.equal(
      messages.includes(
        `${owner}/catalog/model/ModelWritesSkill.java:3: skill is owned by ${owner}/catalog/skill and cannot be used here (update)`,
      ),
      true,
      'same-layer write outside owner must be rejected',
    )
    assert.equal(
      messages.includes(
        `${owner}/harness/access/AccessWritesEnvironment.java:3: environment is owned by ${owner}/environment and cannot be used here (insert into)`,
      ),
      true,
      'higher-layer write outside owner must be rejected',
    )
    assert.equal(
      messages.includes(
        'server/studio/src/main/java/fun/fengwk/kkstudio/studio/infra/postgresql/ChatSpaceReadsHarness.java:3: harness_thread is owned by ' +
          `${owner}/harness/store and cannot be used here (from)`,
      ),
      true,
      'module outside Platform must not read Platform tables',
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
  String affinity = "select 1 from environment_connection ec where exists (select 1 from environment e join user_account u on u.id = e.owner_user_id where e.id = ec.environment_id)";
  String write = "delete from environment_connection where id = ?";
  String unrelated = "select 1 from harness_thread";
  String ownerWrite = "update user_account set disabled_at = now()";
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
      'DurableWorkStore.java:2: user_account',
      'DurableWorkStore.java:3: environment_connection',
      'DurableWorkStore.java:4: harness_thread',
      'DurableWorkStore.java:5: user_account',
      'DurableWorkStore.java:6: environment',
      'OtherStore.java:2: environment_connection',
    ])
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

test('schema convention guard enforces references, deletion rules, timestamps, comments and column docs', () => {
  // Test intent: one violation and one compliant counterpart for every V1 baseline convention.
  const schemaPath = 'server/schema/src/main/resources/db/migration/V1__schema.sql'
  const root = createRoot({
    [schemaPath]: `create table user_account (
    id uuid primary key,
    created_at timestamptz(3) not null default current_timestamp,
    updated_at timestamptz(3) not null default current_timestamp
);
comment on table user_account is '账号';
comment on column user_account.id is '账号 ID';
comment on column user_account.created_at is '创建时间';
comment on column user_account.updated_at is '更新时间';

create table environment (
    id uuid primary key,
    owner_user_id uuid not null references user_account (id) on delete restrict,
    parent_environment_id uuid,
    daemon_instance_id uuid,
    created_at timestamptz(3) not null default current_timestamp,
    updated_at timestamptz(3) not null default current_timestamp,
    -- 语句末检查：同一条 DELETE 删除整棵树。
    constraint fk_environment_parent foreign key (parent_environment_id)
        references environment (id) on delete no action
);
comment on table environment is '环境';
comment on column environment.id is '环境 ID';
comment on column environment.owner_user_id is '无外键：所属账号';
comment on column environment.parent_environment_id is '父环境 ID';
comment on column environment.daemon_instance_id is 'Daemon instance';
comment on column environment.created_at is '创建时间';
comment on column environment.updated_at is '更新时间';

create table durable_work (
    target_kind varchar(16) not null,
    target_id uuid not null,
    required_environment_id uuid references environment (id),
    created_at timestamptz(3) not null default current_timestamp,
    constraint pk_durable_work primary key (target_kind, target_id)
);
comment on table durable_work is '持久化任务';
comment on column durable_work.target_kind is '目标类别';
comment on column durable_work.target_id is '无外键：多态目标';
comment on column durable_work.required_environment_id is '要求的 Environment';
comment on column durable_work.created_at is '创建时间';

create table space (
    id uuid primary key,
    owner_user_id uuid not null,
    title text not null,
    created_at timestamptz(3) not null,
    constraint fk_space_owner foreign key (owner_user_id) references user_account (id) on delete no action
);
comment on column space.id is '空间 ID';
comment on column space.owner_user_id is '所属账号 ID';
comment on column space.title is '标题';
comment on column space.created_at is '创建时间';

alter table environment
    add constraint fk_environment_space foreign key (id) references space (id) on delete cascade;
`,
    'docs/server/work.md': `# Work

### \`durable_work\`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| \`target_kind\` | \`varchar(32)\` | PK | 目标类别 |
| \`target_id\` | \`uuid\` | PK | 多态目标 |
| \`required_environment_id\` | \`uuid\` | FK | 要求的 Environment |
| \`created_at\` | \`timestamptz(3)\` | \`NOT NULL\` | 创建时间 |
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/EnvironmentWrites.java':
      `package fun.fengwk.kkstudio.platform.environment;
class EnvironmentWrites {
  static final String RENAME = """
      update environment set daemon_instance_id = ? where id = ?
      """;
  static final String TOUCH = "update environment e "
      + "set updated_at = current_timestamp where e.id = ?";
  static final String FILTER = "update environment set owner_user_id = ? where updated_at = ?";
  static final String READ = "update environment set created_at = updated_at where id = ?";
  static final String UPSERT = """
      insert into environment (id, owner_user_id) values (?, ?)
      on conflict (id) do update set owner_user_id = excluded.owner_user_id where environment.updated_at = ?;
      insert into environment (id, owner_user_id) values (?, ?)
      on conflict (id) do update set created_at = excluded.updated_at;
      insert into environment (id, owner_user_id) values (?, ?)
      on conflict (id) do update set owner_user_id = excluded.owner_user_id, UPDATED_AT = current_timestamp
      """;
}
`,
    'server/studio/src/main/java/fun/fengwk/kkstudio/studio/ChatSpaceWrites.java':
      `package fun.fengwk.kkstudio.studio;
class ChatSpaceWrites {
  static final String UPSERT = """
      insert into space (id, owner_user_id, title) values (?, ?, ?)
      on conflict (id) do update set title = excluded.title
      """;
}
`,
  })
  try {
    const messages = diagnostics(root).filter(
      (message) =>
        message.startsWith(schemaPath) ||
        /^docs\/server\/work\.md:\d/u.test(message) ||
        message.includes('Writes.java'),
    )
    assert.deepEqual(messages.sort(), [
      'docs/server/work.md:7: durable_work.target_kind 类型 must be the SQL type `varchar(16)`',
      'docs/server/work.md:8: durable_work.target_id 说明 must equal the SQL column comment',
      'server/studio/src/main/java/fun/fengwk/kkstudio/studio/ChatSpaceWrites.java:4: updates space in place, so space must have updated_at',
      ...[11, 13, 4, 8, 9].map((line) =>
        `server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/EnvironmentWrites.java:${line}: update of environment must set updated_at`),
      `${schemaPath}:13: environment.owner_user_id has a foreign key but its comment says 无外键`,
      `${schemaPath}:15: reference environment.daemon_instance_id needs a foreign key or a '无外键：' reason`,
      `${schemaPath}:1: table user_account is never updated in place, so it must not have updated_at`,
      `${schemaPath}:33: foreign key durable_work(required_environment_id) -> environment must declare on delete`,
      `${schemaPath}:33: foreign key durable_work(required_environment_id) -> environment points from server/work to server/platform/runtime against module dependencies`,
      `${schemaPath}:47: space.created_at must be timestamptz(3) not null default current_timestamp`,
      `${schemaPath}:48: on delete no action needs a preceding '-- 语句末检查：' reason`,
      `${schemaPath}:43: table space needs a Chinese comment`,
      `${schemaPath}:15: column environment.daemon_instance_id needs a Chinese comment`,
      `${schemaPath}:56: foreign key environment(id) -> space points from server/platform/runtime to server/studio against module dependencies`,
    ].sort())
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('repository check turns file read failures into named check errors and exit 1', () => {
  // A directory at a required Java source path fails readFileSync with EISDIR on every user.
  const relativePath = 'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/ManualCompactionControl.java'
  const root = createRoot({})
  try {
    mkdirSync(path.join(root, relativePath), { recursive: true })
    const result = spawnSync(process.execPath, [CHECK_SCRIPT, '--root', root], { encoding: 'utf8' })
    assert.equal(result.status, 1, result.stdout)
    assert.ok(
      result.stderr.includes(`${relativePath}: failed to read file`),
      result.stderr,
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('architecture exemptions that never matched a real import no longer bypass gates', () => {
  // Retired entries must reject imports they used to let through.
  const root = createRoot({
    'server/ide/src/main/java/example/DriverRegistryProbe.java': `package example;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
class DriverRegistryProbe {}
`,
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/model/GroupCooldownRepository.java': `package fun.fengwk.kkstudio.platform.catalog.model;
import fun.fengwk.kkstudio.harness.spi.store.ThreadStore;
class GroupCooldownRepository {}
`,
    'server/web/src/main/java/example/ImageTierProbe.java': `package example;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
class ImageTierProbe {}
`,
  })
  try {
    const messages = diagnostics(root)
    assert.ok(
      messages.some((message) => message.includes('DriverRegistryProbe.java') && message.includes('runtime internals')),
      JSON.stringify(messages),
    )
    assert.ok(
      messages.some((message) => message.includes('GroupCooldownRepository.java') && message.includes('harness.spi.store')),
      JSON.stringify(messages),
    )
    assert.ok(
      messages.some((message) => message.includes('ImageTierProbe.java') && message.includes('web must use only declared Harness boundaries')),
      JSON.stringify(messages),
    )
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})
