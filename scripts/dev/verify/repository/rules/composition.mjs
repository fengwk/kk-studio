import { existsSync } from 'node:fs'
import path from 'node:path'
import { javaImports, javaStringLiterals, mainJavaFiles, stripJavaCommentsAndLiterals } from './support/java.mjs'
import { internalMavenGroup, pomDependencies } from './support/maven.mjs'
import { fileLines, lineNumberAt, relativeFromRoot, walkFiles, walkRepositoryFiles } from './support/repository.mjs'

/**
 * web 是唯一应用组合根：生产源码只可接触公开的 Harness 契约包与声明过的组合根类型；Plugin 实现必须保持 runtime 可选，
 * Controller 不得接触 Harness runtime processor。约束只在仓库级检查中维护，模块内不写重复的架构测试。
 */
const webMainJavaRoot = 'server/web/src/main/java'
const webHarnessAllowedPrefixes = [
  'fun.fengwk.kkstudio.harness.runtime.',
  'fun.fengwk.kkstudio.harness.api.',
  'fun.fengwk.kkstudio.harness.spi.',
  'fun.fengwk.kkstudio.harness.codec.',
  'fun.fengwk.kkstudio.harness.tool.',
  'fun.fengwk.kkstudio.harness.environment.',
]
/** 精确按文件放行真实装配；不为 controller、普通 mapper 或任意 Driver 私有包开通配。 */
const webBuiltinImportAllowlist = new Map([
  [
    'fun/fengwk/kkstudio/web/runtime/HarnessRuntimeConfiguration.java',
    [
      'fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver',
      'fun.fengwk.kkstudio.harness.builtin.port.TurnResolver',
      'fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor',
    ],
  ],
  [
    'fun/fengwk/kkstudio/web/runtime/HarnessProcessorConfiguration.java',
    [
      'fun.fengwk.kkstudio.harness.builtin.port.ModelGateway',
      'fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor',
      'fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessorConfig',
      'fun.fengwk.kkstudio.harness.builtin.processor.ModelStreamConfig',
    ],
  ],
  [
    'fun/fengwk/kkstudio/web/runtime/HarnessRealtimeConfiguration.java',
    ['fun.fengwk.kkstudio.harness.builtin.port.ModelCheckpointRequester'],
  ],
])

const webForbiddenImportPrefixes = [
  'fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection',
  'fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry',
]

const webPluginImportPrefix = 'fun.fengwk.kkstudio.plugin.'
const webControllerSourcePrefix = 'server/web/src/main/java/fun/fengwk/kkstudio/web/controller/'
const controllerAnnotation = /@\s*(?:(?:org\.springframework\.web\.bind\.annotation\.)?RestController|(?:org\.springframework\.stereotype\.)?Controller)\b/u
const executionOperation = /\bExecutionOperations\s*\.\s*Operation\b/u
const operationImplementation = /\b(?:implements|new|extends)\s+(?:[\w.]+\s*,\s*)*(?:ExecutionOperations\s*\.\s*)?Operation\b|\bOperation\s+\w+\s*\(/u
const operationSubclass = /\bextends\s+(?:ExecutionThreadOperation|ChatSpaceDelegationOperation)\b/u
const persistenceApi = /\b(?:org\.springframework\.(?:jdbc|transaction)|java\.sql\.(?:Connection|DriverManager|\w*Statement)|Transactional|TransactionTemplate|PlatformTransactionManager|JdbcClient|JdbcTemplate|DataSource|DriverManager)\b/u
// A nested value type such as PluginTransferLedger.Receipt is not a store dependency.
const persistenceType = /\b[A-Z]\w*(?:Repository|Ledger)\b(?!\s*\.)/u
const webHarnessProcessorReference = /\bfun\s*\.\s*fengwk\s*\.\s*kkstudio\s*\.\s*harness\s*\.\s*runtime\s*\.\s*processor\s*\./gu
const webForbiddenPomArtifacts = ['kk-studio-common']
const webRequiredPomArtifacts = [
  'kk-studio-platform-plugin-api',
  'kk-studio-platform-runtime',
  'kk-studio-product',
  'kk-studio-ide',
  'kk-studio-harness-environment',
  'kk-studio-harness-runtime',
  'kk-studio-harness-agent-builtin',
  'kk-studio-harness-model',
]
const webRequiredPluginConfigurationLines = [
  'poll-delay: ${KK_STUDIO_PLUGINS_REFRESH_POLL_DELAY:1h}',
  'lease-duration: ${KK_STUDIO_PLUGINS_REFRESH_LEASE_DURATION:2m}',
]
const businessSqlPattern =
  /^\s*(?:select\s+.+?\s+from|insert\s+into|update\s+.+?\s+set|delete\s+from)\s+/isu

function businessSqlLine(source, code) {
  let previous
  let joined = ''
  let joinedLine
  for (const literal of javaStringLiterals(source)) {
    if (businessSqlPattern.test(literal.text)) {
      return literal.line
    }
    // Only join literal operands adjacent across a real +, ignoring comments and whitespace.
    if (previous && /^\s*\+\s*$/u.test(code.slice(previous.end, literal.start))) {
      joined += literal.text
      if (businessSqlPattern.test(joined)) {
        return joinedLine
      }
    } else {
      joined = literal.text
      joinedLine = literal.line
    }
    previous = literal
  }
  return null
}

/** Plugin 只能是构建期依赖：从运行目录或 classpath 之外动态发现插件一律不接受。 */
const dynamicDiscoveryTokens = ['URLClassLoader', 'ServiceLoader']

export function checkWebArchitecture(context) {
  const webMainRoot = path.join(context.root, webMainJavaRoot)
  if (!existsSync(webMainRoot)) {
    context.addError(`missing web main sources: ${webMainJavaRoot}`)
    return
  }

  for (const { file, imported } of javaImports(context, webMainRoot)) {
    const relativeFile = path.relative(webMainRoot, path.join(context.root, file)).split(path.sep).join('/')
    if (imported.startsWith('fun.fengwk.kkstudio.harness.')) {
      const allowed =
        webHarnessAllowedPrefixes.some((prefix) => imported.startsWith(prefix)) ||
        (webBuiltinImportAllowlist.get(relativeFile) ?? []).includes(imported)
      if (!allowed) {
        context.addError(`${file}: web must use only declared Harness boundaries (${imported})`)
      }
    }
    for (const prefix of webForbiddenImportPrefixes) {
      if (
        imported.startsWith(prefix)
      ) {
        context.addError(`${file}: web must not reference internal implementation (${imported})`)
      }
    }
    if (imported.startsWith(webPluginImportPrefix)) {
      context.addError(`${file}: web production must not import plugin implementations (${imported})`)
    }
  }

  const pomPath = 'server/web/pom.xml'
  if (!existsSync(path.join(context.root, pomPath))) {
    context.addError(`missing web pom: ${pomPath}`)
  } else {
    const dependencies = pomDependencies(context, pomPath)
    for (const dependency of dependencies) {
      if (webForbiddenPomArtifacts.includes(dependency.artifactId)) {
        context.addError(`${dependency.pomPath}: web dependency ${dependency.artifactId} is forbidden in any scope`)
      }
    }
    const directArtifacts = new Set(dependencies
      .filter((dependency) => dependency.pomPath === pomPath && !dependency.profiled && dependency.groupId === internalMavenGroup)
      .map((dependency) => dependency.artifactId))
    for (const artifact of webRequiredPomArtifacts) {
      if (!directArtifacts.has(artifact)) {
        context.addError(`${pomPath}: composition root must declare direct dependency ${artifact}`)
      }
    }
  }

  const applicationYml = 'server/web/src/main/resources/application.yml'
  if (!existsSync(path.join(context.root, applicationYml))) {
    context.addError(`missing web configuration: ${applicationYml}`)
  } else {
    const yml = context.read(applicationYml)
    for (const line of webRequiredPluginConfigurationLines) {
      if (!yml.includes(line)) {
        context.addError(`${applicationYml}: must declare exactly '${line}'`)
      }
    }
  }

  for (const file of walkFiles(webMainRoot).filter((file) => file.endsWith('.java'))) {
    const relativePath = relativeFromRoot(context, file)
    const source = context.read(relativePath)
    for (const token of dynamicDiscoveryTokens) {
      if (source.includes(token)) {
        context.addError(`${relativePath}: must not discover plugins dynamically (${token})`)
      }
    }
    const code = stripJavaCommentsAndLiterals(source)
    if (relativePath.startsWith(webControllerSourcePrefix) || controllerAnnotation.test(code)) {
      for (const match of code.matchAll(webHarnessProcessorReference)) {
        context.addError(
          `${relativePath}:${lineNumberAt(code, match.index)}: controllers must not depend on Harness runtime processors`,
        )
      }
    }
    const sqlLine = businessSqlLine(source, code)
    if (sqlLine !== null) {
      context.addError(`${relativePath}:${sqlLine}: contains direct business SQL query`)
    }
  }
}

/** Both HTTP controllers and execution adapters must delegate persistence and transactions. */
function checkAdapterBoundary(context, file) {
  const source = context.read(file)
  const code = stripJavaCommentsAndLiterals(source)
  // An operation registry or other consumer can mention the interface without implementing it.
  const adapter = operationSubclass.test(code) || (executionOperation.test(code) && operationImplementation.test(code))
  if (!controllerAnnotation.test(code) && !adapter) return

  const directStore = persistenceType.exec(code)
  if (directStore) {
    context.addError(`${file}:${lineNumberAt(code, directStore.index)}: protocol adapters must not depend directly on repositories or ledgers`)
  }
  const persistence = persistenceApi.exec(code)
  if (persistence) {
    context.addError(`${file}:${lineNumberAt(code, persistence.index)}: protocol adapters must delegate JDBC and transactions to application services`)
  }
  // The Web composition root already checks every production file for SQL.
  if (!file.startsWith(`${webMainJavaRoot}/`)) {
    const line = businessSqlLine(source, code)
    if (line !== null) context.addError(`${file}:${line}: protocol adapters must not contain business SQL`)
  }
}

/** platform 不是组合根，且全仓不接受 LangChain4j。 */
export function checkPlatformCompositionBoundary(context) {
  const platformMain = path.join(context.root, 'server/platform/runtime/src/main/java')
  for (const filePath of walkFiles(platformMain).filter((file) => file.endsWith('.java'))) {
    const relativePath = relativeFromRoot(context, filePath)
    for (const { line, text } of fileLines(context, relativePath)) {
      const trimmed = text.trim()
      if (trimmed.startsWith('@SpringBootApplication') || trimmed.startsWith('SpringApplication.run(')) {
        context.addError(`${relativePath}:${line}: platform must not be the Spring Boot entry point`)
      }
      for (const token of dynamicDiscoveryTokens) {
        if (text.includes(token)) {
          context.addError(`${relativePath}:${line}: platform must not discover plugins dynamically (${token})`)
        }
      }
    }
  }

  for (const filePath of walkRepositoryFiles(context.root)) {
    const relativePath = relativeFromRoot(context, filePath)
    if (path.basename(relativePath) === 'pom.xml') {
      for (const { line, text } of fileLines(context, relativePath)) {
        if (text.toLowerCase().includes('langchain4j')) {
          context.addError(`${relativePath}:${line}: LangChain4j dependency must be absent`)
        }
      }
    }
  }
  for (const relativePath of mainJavaFiles(context)) {
    checkAdapterBoundary(context, relativePath)
    for (const { line, text } of fileLines(context, relativePath)) {
      if (
        text.trim().startsWith('import dev.langchain4j.') ||
        text.trim().startsWith('import io.github.langchain4j.')
      ) {
        context.addError(`${relativePath}:${line}: production sources must not import LangChain4j`)
      }
    }
  }
}
