import { existsSync } from 'node:fs'
import path from 'node:path'
import { javaImports, mainJavaFiles } from './support/java.mjs'
import { pomDependencies } from './support/maven.mjs'
import { fileLines, relativeFromRoot, walkFiles, walkRepositoryFiles } from './support/repository.mjs'

/**
 * web 是唯一应用组合根：生产源码只可接触公开的 Harness 契约包与声明过的组合根类型；Plugin 实现必须保持 runtime 可选，
 * Controller 不得接触 Harness runtime processor。约束在仓库级检查中维护，模块内不再写重复的架构测试。
 */
const webMainJavaRoot = 'server/web/src/main/java'
const webHarnessAllowedPrefixes = [
  'fun.fengwk.kkstudio.harness.runtime.',
  'fun.fengwk.kkstudio.harness.api.',
  'fun.fengwk.kkstudio.harness.spi.',
  'fun.fengwk.kkstudio.harness.codec.',
  'fun.fengwk.kkstudio.harness.contributor.api.',
  'fun.fengwk.kkstudio.harness.environment.',
]
const webHarnessValueImports = new Set([
  'fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec',
  'fun.fengwk.kkstudio.harness.model.ImageInputTier',
])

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
  'fun.fengwk.kkstudio.platform.environment.gateway.EnvironmentDaemonGateway',
  'fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection',
  'fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry',
]

const webPluginImportPrefix = 'fun.fengwk.kkstudio.plugin.'
const webControllerSourcePrefix = 'server/web/src/main/java/fun/fengwk/kkstudio/web/controller/'
const webHarnessProcessorPrefix = 'fun.fengwk.kkstudio.harness.runtime.processor.'
const webForbiddenPomArtifacts = ['kk-studio-common']
const webRequiredPomArtifacts = [
  'kk-studio-platform-plugin-api',
  'kk-studio-platform-runtime',
  'kk-studio-canvas-runtime',
  'kk-studio-harness-environment',
  'kk-studio-harness-runtime',
  'kk-studio-harness-agent-builtin',
  'kk-studio-harness-model',
]
const webRequiredPluginConfigurationLines = [
  'poll-delay: ${KK_STUDIO_PLUGINS_REFRESH_POLL_DELAY:1h}',
  'lease-duration: ${KK_STUDIO_PLUGINS_REFRESH_LEASE_DURATION:2m}',
]
const webBusinessSqlPattern =
  /["'`](?:select\s+.+?\s+from|insert\s+into|update\s+.+?\s+set|delete\s+from)\s+/isu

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
        webHarnessValueImports.has(imported) ||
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
    const artifacts = new Set(pomDependencies(context, pomPath).map((dependency) => dependency.artifactId))
    for (const artifact of webForbiddenPomArtifacts) {
      if (artifacts.has(artifact)) {
        context.addError(`${pomPath}: direct dependency ${artifact} is forbidden in any scope`)
      }
    }
    for (const artifact of webRequiredPomArtifacts) {
      if (!artifacts.has(artifact)) {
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
    if (relativePath.startsWith(webControllerSourcePrefix)) {
      for (const [index, line] of source.split('\n').entries()) {
        if (line.includes(webHarnessProcessorPrefix)) {
          context.addError(
            `${relativePath}:${index + 1}: controllers must not depend on Harness runtime processors`,
          )
        }
      }
    }
    const sql = source.match(webBusinessSqlPattern)
    if (sql) {
      context.addError(`${relativePath}: contains direct business SQL query: ${sql[0]}`)
    }
  }
}

/** platform 不是组合根，且全仓不接受 LangChain4j；环境网关只实现能力传输。 */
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

  const environmentGateway =
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/gateway/EnvironmentDaemonGateway.java'
  if (!existsSync(path.join(context.root, environmentGateway))) {
    context.addError(`missing environment gateway: ${environmentGateway}`)
  } else {
    const source = context.read(environmentGateway)
    for (const token of ['fun.fengwk.kkstudio.harness.tool.', 'RemoteTool']) {
      if (source.includes(token)) {
        context.addError(`${environmentGateway}: environment gateway must use capability terminology, found ${token}`)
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
